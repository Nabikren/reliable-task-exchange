#!/usr/bin/env bash
# Полная воспроизводимая проверка этапов C01–C02 (Linux/macOS/WSL/Git Bash).
# Требуется только Docker (+ Compose v2). Java не нужна: Maven выполняется в контейнере JDK 21.
# Node используется локально, если он есть, иначе — в контейнере node:22.
#
#   scripts/verify.sh             # все шаги
#   scripts/verify.sh maven       # отдельные шаги: maven | frontend | config | stack
#   KEEP_STACK=1 scripts/verify.sh stack   # не удалять проверочный стек в конце
#
# Проверочный стек поднимается в ОТДЕЛЬНОМ Compose-проекте rte-verify с другими портами и
# собственными volume, поэтому рабочие данные проекта reliable-task-exchange не затрагиваются.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

# Лог каждого запуска: .verify/verify-<UTC>.log (каталог исключён из Git).
mkdir -p .verify
LOG_FILE=".verify/verify-$(date -u +%Y%m%dT%H%M%SZ).log"
RESULT_FILE=".verify/last-result.txt"
exec > >(tee -a "$LOG_FILE") 2>&1
echo "RUNNING $(date -u +%FT%TZ)" > "$RESULT_FILE"

JDK_IMAGE="eclipse-temurin:21.0.13.1_2-jdk-noble"
NODE_IMAGE="node:22.22-alpine"
VERIFY_PROJECT="${VERIFY_PROJECT:-rte-verify}"
# R02-P2-001: посторонняя общая переменная LOG_FORMAT (значение, неизвестное Spring Boot) не должна влиять ни на
# Maven-тесты, ни на Compose. Проект читает только RTE_LOG_FORMAT, поэтому проверки идут с враждебным значением.
export LOG_FORMAT=json
export FRONTEND_PORT="${VERIFY_FRONTEND_PORT:-13000}"
export BACKEND_PORT="${VERIFY_BACKEND_PORT:-18080}"
export EMULATOR_PORT="${VERIFY_EMULATOR_PORT:-18081}"

ENV_FILE=".env"; [ -f "$ENV_FILE" ] || ENV_FILE=".env.example"
envval() { # значение из .env/.env.example с запасным значением
  local v; v="$(grep -E "^$1=" "$ENV_FILE" | tail -1 | cut -d= -f2- || true)"; echo "${v:-$2}"
}
BACKEND_DB_NAME="$(envval BACKEND_DB_NAME backend)"; BACKEND_DB_USER="$(envval BACKEND_DB_USER backend)"
EMULATOR_DB_NAME="$(envval EMULATOR_DB_NAME emulator)"; EMULATOR_DB_USER="$(envval EMULATOR_DB_USER emulator)"

step() { printf '\n=== %s ===\n' "$*"; }
pass() { printf '  PASS  %s\n' "$*"; }
fail() { printf '  FAIL  %s\n' "$*" >&2; echo "FAIL $(date -u +%FT%TZ) $*" > "$RESULT_FILE"; exit 1; }
trap 'rc=$?; [ $rc -ne 0 ] && ! grep -q "^FAIL" "$RESULT_FILE" && echo "FAIL $(date -u +%FT%TZ) exit $rc (line $LINENO)" > "$RESULT_FILE"' EXIT

dc() { docker compose -p "$VERIFY_PROJECT" "$@"; }
sql() { # sql <service> <user> <db> <query>
  dc exec -T "$1" psql -v ON_ERROR_STOP=1 -U "$2" -d "$3" -tAc "$4" | tr -d '\r' | tr -d ' '
}
http_code() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
expect_code() { # expect_code <expected> <description> <curl args...>
  local expected="$1" desc="$2"; shift 2
  local got; got="$(http_code "$@")"
  [ "$got" = "$expected" ] && pass "$desc -> $got" || fail "$desc: ожидался $expected, получен $got"
}
expect_eq() { [ "$2" = "$3" ] && pass "$1 = $3" || fail "$1: ожидалось '$3', получено '$2'"; }
post_task() { # post_task <base-url> <idempotency-key> <title> -> "<http-code> <taskId|-> <Idempotent-Replayed|->"
  local body headers code id replayed
  local demo_auth="initiator:initiator-demo" # демо-учётка seed V1, gitleaks:allow
  body="$(mktemp)"; headers="$(mktemp)"
  code="$(curl -s -o "$body" -D "$headers" -w '%{http_code}' -u "$demo_auth" \
    -H "Idempotency-Key: $2" -H 'Content-Type: application/json' \
    -d "{\"title\": \"$3\", \"description\": \"verify smoke\"}" "$1/api/initiator/tasks")"
  id="$(grep -o '"taskId":"[^"]*"' "$body" | head -1 | cut -d'"' -f4 || true)"
  replayed="$(grep -i '^Idempotent-Replayed:' "$headers" | tr -d '\r' | awk '{print $2}' || true)"
  rm -f "$body" "$headers"
  echo "$code ${id:--} ${replayed:--}"
}

# unzip нужен Maven Wrapper (SHA-256 зафиксирован для .zip-дистрибутива Maven).
MAVEN_IN_CONTAINER="apt-get update -qq && apt-get install -y -qq --no-install-recommends unzip >/dev/null \
  && sed -i 's/\r\$//' mvnw && chmod +x mvnw && ./mvnw -B -ntp verify"

run_maven() {
  step "1. Maven: unit/context tests + Testcontainers smoke (./mvnw verify)"
  if command -v java >/dev/null 2>&1 && java -version 2>&1 | grep -qE 'version "21'; then
    ./mvnw -B -ntp verify
  else
    docker run --rm \
      -v "$ROOT":/workspace -w /workspace \
      -v rte-maven-repo:/root/.m2 \
      -v /var/run/docker.sock:/var/run/docker.sock \
      --add-host=host.docker.internal:host-gateway \
      -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal \
      "$JDK_IMAGE" sh -c "$MAVEN_IN_CONTAINER"
  fi
  pass "maven verify"
}

run_frontend() {
  step "2. Frontend: typecheck, unit tests, production build"
  local cmd="npm ci --no-audit --no-fund && npm run typecheck && npm test && npm run build"
  if command -v npm >/dev/null 2>&1; then
    (cd frontend && sh -c "$cmd")
  else
    docker run --rm -v "$ROOT/frontend":/app -w /app "$NODE_IMAGE" sh -c "$cmd"
  fi
  pass "frontend typecheck/test/build"
}

run_config() {
  step "3. docker compose config"
  docker compose config -q
  pass "docker compose config"
}

check_health_all() {
  expect_code 200 "backend  GET /api/health" "http://localhost:$BACKEND_PORT/api/health"
  expect_code 200 "emulator GET /api/health" "http://localhost:$EMULATOR_PORT/api/health"
  expect_code 200 "frontend GET /" "http://localhost:$FRONTEND_PORT/"
  expect_code 200 "frontend -> backend proxy /backend/api/health" "http://localhost:$FRONTEND_PORT/backend/api/health"
  expect_code 200 "frontend -> emulator proxy /emulator/api/health" "http://localhost:$FRONTEND_PORT/emulator/api/health"
}

check_data() { # check_data <phase>
  expect_eq "[$1] backend flyway V1..V3" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" \
    "select string_agg(version||':'||success, ',' order by installed_rank) from flyway_schema_history where version is not null")" "1:true,2:true,3:true"
  expect_eq "[$1] emulator flyway V1" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select string_agg(version||':'||success, ',') from flyway_schema_history where version is not null")" "1:true"
  expect_eq "[$1] backend seed" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" \
    "select string_agg(username||'/'||role, ',' order by id) from demo_user")" "initiator/INITIATOR,operator/OPERATOR"
  expect_eq "[$1] emulator seed" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select count(*) from emulator_setting where setting_key = 'instance.label'")" "1"
}

run_stack() {
  step "4. Clean Compose build/up ($VERIFY_PROJECT, порты $FRONTEND_PORT/$BACKEND_PORT/$EMULATOR_PORT)"
  dc down -v --remove-orphans >/dev/null 2>&1 || true
  dc build --pull
  dc up -d --wait --wait-timeout 300
  [ "$(dc ps --status running -q | wc -l | tr -d ' ')" = "5" ] && pass "запущено 5 контейнеров" || fail "ожидалось 5 контейнеров"
  check_health_all
  check_data "after up"

  step "5. Серверное разграничение ролей (seed-пользователи, HTTP Basic)"
  local b="http://localhost:$BACKEND_PORT"
  expect_code 401 "anonymous  /api/me" "$b/api/me"
  expect_code 200 "initiator  /api/initiator/access-probe" -u initiator:initiator-demo "$b/api/initiator/access-probe"
  expect_code 403 "initiator  /api/operator/access-probe" -u initiator:initiator-demo "$b/api/operator/access-probe"
  expect_code 200 "operator   /api/operator/access-probe" -u operator:operator-demo "$b/api/operator/access-probe"
  expect_code 403 "operator   /api/initiator/access-probe" -u operator:operator-demo "$b/api/initiator/access-probe"

  step "5a. Идемпотентное создание задания (C02)"
  task_key="verify-$(date -u +%Y%m%dT%H%M%SZ)-$$"
  local created task_id
  created="$(post_task "$b" "$task_key" "verify smoke")"
  task_id="$(echo "$created" | cut -d' ' -f2)"
  expect_eq "POST /api/initiator/tasks (новый ключ)" "$(echo "$created" | cut -d' ' -f1,3)" "201 false"
  expect_eq "повтор того же submit" "$(post_task "$b" "$task_key" "verify smoke")" "200 $task_id true"
  expect_eq "тот же ключ, другой payload" "$(post_task "$b" "$task_key" "other payload" | cut -d' ' -f1)" "409"
  expect_eq "task/idempotency/audit/outbox" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" \
    "select (select count(*) from task where task_id = '$task_id')||'/'||(select count(*) from task_idempotency where task_id = '$task_id')||'/'||(select count(*) from task_audit_event where task_id = '$task_id')||'/'||(select count(*) from task_outbox where task_id = '$task_id' and status = 'PENDING')")" "1/1/1/1"
  # C03: worker в обычном Compose выключен до появления эмулятора C04 — попыток доставки нет.
  expect_eq "worker выключен: попыток доставки нет" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME"     "select count(*) from task_delivery_attempt")" "0"
  expect_code 200 "operator GET /api/operator/tasks/{id}/attempts" -u operator:operator-demo "$b/api/operator/tasks/$task_id/attempts"
  expect_code 403 "operator POST /api/initiator/tasks" -u operator:operator-demo -H "Idempotency-Key: $task_key-op" \
    -H 'Content-Type: application/json' -d '{"title":"t","description":"d"}' "$b/api/initiator/tasks"
  expect_code 200 "operator GET /api/operator/tasks/{id}/audit" -u operator:operator-demo "$b/api/operator/tasks/$task_id/audit"

  step "6. Изоляция БД: backend <-/-> emulator"
  if dc exec -T backend getent hosts emulator-db >/dev/null 2>&1; then fail "backend разрешает имя emulator-db"; else pass "backend не видит emulator-db в сети"; fi
  if dc exec -T emulator getent hosts backend-db >/dev/null 2>&1; then fail "emulator разрешает имя backend-db"; else pass "emulator не видит backend-db в сети"; fi
  if dc exec -T backend curl -s -m 3 telnet://emulator-db:5432 >/dev/null 2>&1; then fail "backend достучался до emulator-db:5432"; else pass "backend: TCP emulator-db:5432 недоступен"; fi
  if dc exec -T emulator curl -s -m 3 telnet://backend-db:5432 >/dev/null 2>&1; then fail "emulator достучался до backend-db:5432"; else pass "emulator: TCP backend-db:5432 недоступен"; fi
  expect_eq "роль '$BACKEND_DB_USER' в emulator-db" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select count(*) from pg_roles where rolname = '$BACKEND_DB_USER'")" "0"
  expect_eq "роль '$EMULATOR_DB_USER' в backend-db" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" \
    "select count(*) from pg_roles where rolname = '$EMULATOR_DB_USER'")" "0"
  expect_eq "таблица demo_user в emulator-db" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select coalesce(to_regclass('public.demo_user')::text, 'absent')")" "absent"
  expect_eq "таблица emulator_setting в backend-db" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" \
    "select coalesce(to_regclass('public.emulator_setting')::text, 'absent')")" "absent"

  step "7. Сохранность данных: restart и down/up без -v"
  local marker="verify-$(date -u +%Y%m%dT%H%M%SZ)"
  local b_installed e_installed
  b_installed="$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" "select installed_on from flyway_schema_history where version = '1'")"
  e_installed="$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" "select installed_on from flyway_schema_history where version = '1'")"
  sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" "create table if not exists verify_marker(v text primary key); insert into verify_marker values ('$marker')" >/dev/null
  sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" "insert into emulator_setting(setting_key, setting_value) values ('verify.marker', '$marker')" >/dev/null

  dc restart
  dc up -d --wait --wait-timeout 300
  check_health_all
  check_data "after restart"

  dc down
  dc up -d --wait --wait-timeout 300
  check_health_all
  check_data "after down/up"
  expect_eq "backend marker" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" "select count(*) from verify_marker where v = '$marker'")" "1"
  expect_eq "emulator marker" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" "select count(*) from emulator_setting where setting_value = '$marker'")" "1"
  expect_eq "backend V1 не переприменялась" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" "select installed_on from flyway_schema_history where version = '1'")" "$b_installed"
  expect_eq "emulator V1 не переприменялась" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" "select installed_on from flyway_schema_history where version = '1'")" "$e_installed"
  expect_eq "повтор submit после down/up" "$(post_task "http://localhost:$BACKEND_PORT" "$task_key" "verify smoke")" \
    "200 $task_id true"

  if [ "${KEEP_STACK:-0}" = "1" ]; then
    echo "Проверочный стек оставлен: docker compose -p $VERIFY_PROJECT down -v"
  else
    dc down -v --remove-orphans
    pass "проверочный стек $VERIFY_PROJECT удалён (рабочие volume не затронуты)"
  fi
}

STEPS=("$@"); [ ${#STEPS[@]} -eq 0 ] && STEPS=(config maven frontend stack)
for s in "${STEPS[@]}"; do
  case "$s" in
    maven) run_maven ;; frontend) run_frontend ;; config) run_config ;; stack) run_stack ;;
    *) fail "неизвестный шаг: $s" ;;
  esac
done
printf '\nВСЕ ПРОВЕРКИ ПРОЙДЕНЫ: %s\n' "${STEPS[*]}"
echo "PASS $(date -u +%FT%TZ) ${STEPS[*]}" > "$RESULT_FILE"
