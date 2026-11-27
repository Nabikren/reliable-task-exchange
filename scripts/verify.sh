#!/usr/bin/env bash
# Полная воспроизводимая проверка этапов C01–C05 (Linux/macOS/WSL/Git Bash).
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
# Короткий таймаут ответа backend делает smoke потери ответа быстрым (lease 30 с > 2 с + 3 с + 2 с).
export RTE_DELIVERY_REQUEST_TIMEOUT=3s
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
json_field() { # json_field <name> — строковое или числовое поле плоского JSON из stdin
  tr -d '\r\n' | grep -o "\"$1\":[ ]*\"\{0,1\}[^\",}]*" | head -1 | sed -E "s/\"$1\":[ ]*\"?//"
}
task_status() { # task_status <base-url> <taskId>
  curl -s -u initiator:initiator-demo "$1/api/initiator/tasks/$2" | json_field status # демо-учётка, gitleaks:allow
}
emu_count() { # emu_count <taskId> -> JSON execution-count эмулятора
  curl -s "http://localhost:$EMULATOR_PORT/api/diagnostics/execution-count?taskId=$1"
}
wait_for() { # wait_for <описание> <таймаут-с> <команда...>: ограниченное ожидание асинхронного события
  local desc="$1" timeout="$2"; shift 2
  local deadline=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    if "$@"; then pass "$desc"; return 0; fi
    sleep 0.5
  done
  fail "$desc: не дождались за $timeout с"
}
status_is() { [ "$(task_status "$1" "$2")" = "$3" ]; }
emu_state_is() { [ "$(emu_count "$1" | json_field state)" = "$2" ]; }
emu_executions_are() { [ "$(emu_count "$1" | json_field executionCount)" = "$2" ]; }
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

bsql() { sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" "$1"; }
esql() { sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" "$1"; }
bsql_is() { [ "$(bsql "$1")" = "$2" ]; }
esql_is() { [ "$(esql "$1")" = "$2" ]; }
biz_status() { # biz_status <base-url> <taskId> — бизнес-исход C05
  curl -s -u initiator:initiator-demo "$1/api/initiator/tasks/$2" | json_field businessStatus # демо-учётка, gitleaks:allow
}
biz_is() { [ "$(biz_status "$1" "$2")" = "$3" ]; }
report_has() { # отчёт выполненных инициатора содержит задание
  curl -s -u initiator:initiator-demo "$1/api/initiator/reports/completed?size=100" | grep -q "\"taskId\":\"$2\"" # gitleaks:allow
}
queue_has() { # очередь инцидентов оператора содержит задание
  curl -s -u operator:operator-demo "$1/api/operator/incidents?size=100" | grep -q "\"taskId\":\"$2\"" # gitleaks:allow
}
set_plan() { curl -s -X PUT -H 'Content-Type: application/json' -d "$2" "$1/api/control/fault-plan" >/dev/null; }
new_task() { post_task "$1" "$2" "$3" | cut -d' ' -f2; }
operator_post() { # operator_post <url> <idempotency-key|-> <json|-> -> "<http-code>" и тело в $OP_BODY
  local out; out="$(mktemp)"
  local args=(-s -o "$out" -w '%{http_code}' -u operator:operator-demo -X POST) # демо-учётка, gitleaks:allow
  [ "$2" != "-" ] && args+=(-H "Idempotency-Key: $2")
  [ "$3" != "-" ] && args+=(-H 'Content-Type: application/json' -d "$3")
  OP_CODE="$(curl "${args[@]}" "$1")"
  OP_BODY="$(tr -d '\r\n' < "$out")"
  rm -f "$out"
}
codes_of() { grep -o '"code": *"[^"]*"' | sed -E 's/.*"([^"]*)"$/\1/' | sort | paste -sd, -; }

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

host_ips() { # host_ips [bind] — HostIp опубликованных портов по умолчанию docker-compose.yml (без .env)
  : > .verify/empty.env
  local json
  if [ -n "${1:-}" ]; then
    json="$(RTE_HOST_BIND_ADDRESS="$1" docker compose --env-file .verify/empty.env config --format json)"
  else
    json="$(env -u RTE_HOST_BIND_ADDRESS docker compose --env-file .verify/empty.env config --format json)"
  fi
  printf '%s' "$json" | tr -d ' \r\n' | grep -o '"host_ip":"[^"]*"' | sed 's/"host_ip":"//; s/"$//' | sort | uniq -c \
    | awk '{printf "%s%sx%s", sep, $2, $1; sep=","}'
}
check_bindings() { # фактические host-привязки запущенного стека
  local bind="${RTE_HOST_BIND_ADDRESS:-$(envval RTE_HOST_BIND_ADDRESS 127.0.0.1)}"
  expect_eq "backend опубликован на" "$(dc port backend 8080 | tr -d '\r')" "$bind:$BACKEND_PORT"
  expect_eq "emulator опубликован на" "$(dc port emulator 8081 | tr -d '\r')" "$bind:$EMULATOR_PORT"
  expect_eq "frontend опубликован на" "$(dc port frontend 80 | tr -d '\r')" "$bind:$FRONTEND_PORT"
}

run_config() {
  step "3. docker compose config"
  docker compose config -q
  pass "docker compose config"
  # G02-P2-003: по умолчанию все три host-порта (включая frontend-proxy к control API эмулятора) — только loopback.
  expect_eq "HostIp по умолчанию (3 порта)" "$(host_ips)" "127.0.0.1x3"
  expect_eq "HostIp при RTE_HOST_BIND_ADDRESS=0.0.0.0" "$(host_ips 0.0.0.0)" "0.0.0.0x3"
}

check_health_all() {
  expect_code 200 "backend  GET /api/health" "http://localhost:$BACKEND_PORT/api/health"
  expect_code 200 "emulator GET /api/health" "http://localhost:$EMULATOR_PORT/api/health"
  expect_code 200 "frontend GET /" "http://localhost:$FRONTEND_PORT/"
  expect_code 200 "frontend -> backend proxy /backend/api/health" "http://localhost:$FRONTEND_PORT/backend/api/health"
  expect_code 200 "frontend -> emulator proxy /emulator/api/health" "http://localhost:$FRONTEND_PORT/emulator/api/health"
}

check_data() { # check_data <phase>
  expect_eq "[$1] backend flyway V1..V6" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" \
    "select string_agg(version||':'||success, ',' order by installed_rank) from flyway_schema_history where version is not null")" "1:true,2:true,3:true,4:true,5:true,6:true"
  expect_eq "[$1] emulator flyway V1..V3" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select string_agg(version||':'||success, ',' order by installed_rank) from flyway_schema_history where version is not null")" "1:true,2:true,3:true"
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
  check_bindings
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
  expect_eq "task/idempotency/TASK_CREATED/outbox" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" \
    "select (select count(*) from task where task_id = '$task_id')||'/'||(select count(*) from task_idempotency where task_id = '$task_id')||'/'||(select count(*) from task_audit_event where task_id = '$task_id' and event_type = 'TASK_CREATED')||'/'||(select count(*) from task_outbox where task_id = '$task_id')")" "1/1/1/1"
  expect_code 200 "operator GET /api/operator/tasks/{id}/attempts" -u operator:operator-demo "$b/api/operator/tasks/$task_id/attempts"
  expect_code 403 "operator POST /api/initiator/tasks" -u operator:operator-demo -H "Idempotency-Key: $task_key-op" \
    -H 'Content-Type: application/json' -d '{"title":"t","description":"d"}' "$b/api/initiator/tasks"
  expect_code 200 "operator GET /api/operator/tasks/{id}/audit" -u operator:operator-demo "$b/api/operator/tasks/$task_id/audit"

  step "5b. Доставка в эмулятор и независимая проверка однократного исполнения (C04)"
  local e="http://localhost:$EMULATOR_PORT" business_key
  wait_for "backend: задание DELIVERY_ACCEPTED" 60 status_is "$b" "$task_id" DELIVERY_ACCEPTED
  wait_for "эмулятор: операция EXECUTED" 30 emu_state_is "$task_id" EXECUTED
  business_key="$(emu_count "$task_id" | json_field businessKey)"
  expect_eq "эмулятор API: executionCount" "$(emu_count "$task_id" | json_field executionCount)" "1"
  expect_eq "эмулятор API: принятых попыток" "$(emu_count "$task_id" | json_field attemptCount)" "1"
  expect_eq "emulator-db SQL: исполнений businessKey" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select count(*) from ext_execution where business_key = '$business_key'")" "1"
  expect_eq "attemptId backend = attemptId эмулятора" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select attempt_id from ext_delivery_attempt where business_key = '$business_key'")" \
    "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" "select attempt_id from task_delivery_attempt where task_id = '$task_id' and outcome = 'ACKNOWLEDGED'")"
  expect_eq "businessKey backend = businessKey эмулятора" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" \
    "select business_key from task where task_id = '$task_id'")" "$business_key"
  expect_eq "result outbox эмулятора: одна отправка результата" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select count(*) from ext_result_dispatch where business_key = '$business_key'")" "1"

  step "5c. Потеря ответа после исполнения: новый attemptId, тот же businessKey, одно исполнение"
  expect_eq "fault plan установлен" "$(curl -s -X PUT -H 'Content-Type: application/json' \
    -d '{"deliveryMode":"LOSE_RESPONSE_AFTER_EXECUTION","deliveryRemaining":1,"resultMode":"NORMAL","resultRemaining":0,"resultDelayMs":0}' \
    "$e/api/control/fault-plan" | json_field deliveryMode)" "LOSE_RESPONSE_AFTER_EXECUTION"
  local lost_id lost_bk
  lost_id="$(post_task "$b" "$task_key-lost" "verify lost response" | cut -d' ' -f2)"
  wait_for "эмулятор исполнил операцию до ACK" 30 emu_executions_are "$lost_id" 1
  expect_eq "backend ещё не получил ACK" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" \
    "select count(*) from task_delivery_attempt where task_id = '$lost_id' and outcome = 'ACKNOWLEDGED'")" "0"
  wait_for "backend: после повтора DELIVERY_ACCEPTED" 90 status_is "$b" "$lost_id" DELIVERY_ACCEPTED
  lost_bk="$(emu_count "$lost_id" | json_field businessKey)"
  expect_eq "backend: первая попытка UNKNOWN, затем ACKNOWLEDGED" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" \
    "select string_agg(outcome, ',' order by attempt_number) from task_delivery_attempt where task_id = '$lost_id'")" "UNKNOWN,ACKNOWLEDGED"
  expect_eq "попытки backend и эмулятора совпадают" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select string_agg(attempt_id::text, ',' order by attempt_id) from ext_delivery_attempt where business_key = '$lost_bk'")" \
    "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" "select string_agg(attempt_id::text, ',' order by attempt_id) from task_delivery_attempt where task_id = '$lost_id'")"
  expect_eq "эмулятор: RESPONSE_LOST, затем ACK_SENT" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select string_agg(response_disposition, ',' order by accept_seq) from ext_delivery_attempt where business_key = '$lost_bk'")" "RESPONSE_LOST,ACK_SENT"
  expect_eq "эмулятор API: executionCount после повтора" "$(emu_count "$lost_id" | json_field executionCount)" "1"
  expect_eq "emulator-db: максимум исполнений на businessKey" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select coalesce(max(c), 0) from (select count(*) c from ext_execution group by business_key) x")" "1"

  step "5d. NORMAL: callback результата -> подтверждённое исполнение и отчёт (C05)"
  wait_for "backend: задание COMPLETED (подтверждённый результат)" 60 biz_is "$b" "$task_id" COMPLETED
  wait_for "отчёт выполненных содержит задание" 10 report_has "$b" "$task_id"
  expect_eq "эмулятор: отправка результата DELIVERED" "$(esql "select string_agg(state, ',') from ext_result_dispatch where business_key = '$business_key'")" "DELIVERED"
  expect_eq "backend: receipt/сообщение/подтверждение" "$(bsql "select (select count(*) from task_result_receipt where task_id = '$task_id' and outcome = 'ACCEPTED')||'/'||(select count(*) from task_result_message where task_id = '$task_id')||'/'||(select count(*) from task_audit_event where task_id = '$task_id' and event_type = 'EXECUTION_CONFIRMED')")" "1/1/1"
  expect_eq "статус доставки остаётся отдельным (DELIVERY_ACCEPTED)" "$(task_status "$b" "$task_id")" "DELIVERY_ACCEPTED"
  expect_eq "эмулятор API: executionCount" "$(emu_count "$task_id" | json_field executionCount)" "1"
  wait_for "потерянный ответ: одно подтверждение исполнения" 60 biz_is "$b" "$lost_id" COMPLETED
  expect_eq "потерянный ответ: EXECUTION_CONFIRMED и executionCount" "$(bsql "select count(*) from task_audit_event where task_id = '$lost_id' and event_type = 'EXECUTION_CONFIRMED'")/$(emu_count "$lost_id" | json_field executionCount)" "1/1"

  step "5e. DUPLICATE: два receipt, одно логическое сообщение, одно подтверждение"
  set_plan "$e" '{"deliveryMode":"NORMAL","deliveryRemaining":0,"resultMode":"DUPLICATE","resultRemaining":1,"resultDelayMs":0}'
  local dup_id; dup_id="$(new_task "$b" "$task_key-dup" "verify duplicate")"
  wait_for "DUPLICATE: два receipt (ACCEPTED, DUPLICATE)" 60 bsql_is "select string_agg(outcome, ',' order by arrival_seq) from task_result_receipt where task_id = '$dup_id'" "ACCEPTED,DUPLICATE"
  expect_eq "DUPLICATE: сообщений/подтверждений/исполнений" "$(bsql "select (select count(*) from task_result_message where task_id = '$dup_id')||'/'||(select count(*) from task_audit_event where task_id = '$dup_id' and event_type = 'EXECUTION_CONFIRMED')")/$(emu_count "$dup_id" | json_field executionCount)" "1/1/1"
  expect_eq "DUPLICATE: бизнес-исход" "$(biz_status "$b" "$dup_id")" "COMPLETED"
  expect_eq "DUPLICATE: дубль с наибольшим arrival_seq — текущее вхождение (C05R1)" "$(bsql "select (r.current_arrival_seq = (select max(arrival_seq) from task_result_receipt x where x.task_id = r.task_id))::text||'/'||(r.confirmed_arrival_seq < r.current_arrival_seq)::text from task_result_state r where r.task_id = '$dup_id'")" "true/true"

  step "5f. OLD_AFTER_NEW: позднее STARTED — текущее по arrival order, подтверждение не откатилось"
  set_plan "$e" '{"deliveryMode":"NORMAL","deliveryRemaining":0,"resultMode":"OLD_AFTER_NEW","resultRemaining":1,"resultDelayMs":0}'
  local old_id; old_id="$(new_task "$b" "$task_key-old" "verify old after new")"
  wait_for "OLD_AFTER_NEW: два принятых сообщения" 60 bsql_is "select count(*) from task_result_message where task_id = '$old_id'" "2"
  expect_eq "OLD_AFTER_NEW: текущее/подтверждённое" "$(bsql "select r.current_result_status||'/'||m.result_status from task_result_state r join task_result_message m on m.message_id = r.confirmed_message_id where r.task_id = '$old_id'")" "STARTED/COMPLETED"
  expect_eq "OLD_AFTER_NEW: внешнее время позднего сообщения раньше" "$(bsql "select (select external_created_at from task_result_message where task_id = '$old_id' and result_status = 'STARTED') < (select external_created_at from task_result_message where task_id = '$old_id' and result_status = 'COMPLETED')")" "t"
  expect_eq "OLD_AFTER_NEW: бизнес-исход остаётся COMPLETED" "$(biz_status "$b" "$old_id")" "COMPLETED"

  step "5g. MALFORMED: backend сохраняет отклонённый receipt (4xx), эмулятор паркует отправку без цикла"
  local malformed_before; malformed_before="$(bsql "select count(*) from task_result_receipt where outcome = 'MALFORMED_JSON'")"
  set_plan "$e" '{"deliveryMode":"NORMAL","deliveryRemaining":0,"resultMode":"MALFORMED","resultRemaining":1,"resultDelayMs":0}'
  local bad_id bad_bk; bad_id="$(new_task "$b" "$task_key-malformed" "verify malformed")"
  wait_for "MALFORMED: эмулятор исполнил операцию" 60 emu_executions_are "$bad_id" 1
  bad_bk="$(emu_count "$bad_id" | json_field businessKey)"
  wait_for "MALFORMED: отправка эмулятора PARKED (HTTP_400)" 60 esql_is "select state||':'||last_error_code from ext_result_dispatch where business_key = '$bad_bk'" "PARKED:HTTP_400"
  expect_eq "MALFORMED: backend сохранил receipt MALFORMED_JSON" "$(bsql "select count(*) from task_result_receipt where outcome = 'MALFORMED_JSON'")" "$((malformed_before + 1))"
  sleep 3
  expect_eq "MALFORMED: автоматического цикла нет (одна отправка)" "$(esql "select count(*) from ext_result_send_attempt a join ext_result_dispatch d on d.dispatch_id = a.dispatch_id where d.business_key = '$bad_bk'")" "1"
  expect_eq "MALFORMED: задание не стало COMPLETED" "$(biz_status "$b" "$bad_id")" "IN_PROGRESS"
  if report_has "$b" "$bad_id"; then fail "MALFORMED-задание попало в отчёт"; else pass "MALFORMED-задание не в отчёте"; fi

  step "5h. Resolve-without-result: инцидент закрыт, отчёт пуст; поздний COMPLETED включает задание"
  set_plan "$e" '{"deliveryMode":"CONTENT_REJECTED","deliveryRemaining":2,"resultMode":"NORMAL","resultRemaining":0,"resultDelayMs":0}'
  local res_id miss_id
  res_id="$(new_task "$b" "$task_key-resolve" "verify resolve")"
  wait_for "задание DELIVERY_PROBLEM (422 эмулятора)" 60 status_is "$b" "$res_id" DELIVERY_PROBLEM
  miss_id="$(new_task "$b" "$task_key-missing" "verify missing operation")"
  wait_for "второе задание DELIVERY_PROBLEM" 60 status_is "$b" "$miss_id" DELIVERY_PROBLEM
  wait_for "инцидент в очереди оператора" 10 queue_has "$b" "$res_id"
  expect_eq "бизнес-исход до закрытия" "$(biz_status "$b" "$res_id")" "ACTION_REQUIRED"
  operator_post "$b/api/operator/tasks/$res_id/resolve-without-result" "$task_key-resolve-op" '{"reason":"verify: closed without result"}'
  expect_eq "resolve-without-result" "$OP_CODE/$(echo "$OP_BODY" | json_field newState)/$(echo "$OP_BODY" | json_field executionConfirmed)" "200/RESOLVED_WITHOUT_RESULT/false"
  operator_post "$b/api/operator/tasks/$res_id/resolve-without-result" "$task_key-resolve-op" '{"reason":"verify: closed without result"}'
  expect_eq "повтор resolve (идемпотентно)" "$OP_CODE/$(echo "$OP_BODY" | json_field replayed)" "200/true"
  if queue_has "$b" "$res_id"; then fail "инцидент остался в очереди"; else pass "инцидент исчез из очереди"; fi
  if report_has "$b" "$res_id"; then fail "закрытое без результата задание в отчёте"; else pass "отчёт не содержит закрытое без результата задание"; fi
  expect_eq "бизнес-исход после закрытия" "$(biz_status "$b" "$res_id")" "CLOSED_WITHOUT_RESULT"
  operator_post "$b/api/operator/tasks/$res_id/retry" "$task_key-retry-op" '{"reason":"verify: partner fixed the data"}'
  expect_eq "ручной повтор после закрытия" "$OP_CODE" "202"
  wait_for "поздний результат: задание COMPLETED" 90 biz_is "$b" "$res_id" COMPLETED
  wait_for "поздний результат: задание в отчёте" 10 report_has "$b" "$res_id"
  expect_eq "аудит: закрытие и подтверждение" "$(bsql "select string_agg(event_type, ',' order by event_id) from task_audit_event where task_id = '$res_id' and event_type in ('INCIDENT_OPENED','INCIDENT_RESOLVED_WITHOUT_RESULT','EXECUTION_CONFIRMED')")" "INCIDENT_OPENED,INCIDENT_RESOLVED_WITHOUT_RESULT,EXECUTION_CONFIRMED"

  step "5i. Reconciliation через HTTP diagnostics API эмулятора (ничего не исправляет)"
  operator_post "$b/api/operator/tasks/$task_id/reconciliations" - -
  expect_eq "сверка NORMAL" "$OP_CODE/$(echo "$OP_BODY" | json_field status)" "201/MATCHED"
  local before_bad; before_bad="$(bsql "select t.status||'/'||o.status||'/'||(select count(*) from task_result_state r where r.task_id = t.task_id) from task t join task_outbox o on o.task_id = t.task_id where t.task_id = '$bad_id'")"
  operator_post "$b/api/operator/tasks/$bad_id/reconciliations" - -
  expect_eq "сверка MALFORMED: расхождения" "$OP_CODE/$(echo "$OP_BODY" | json_field status)/$(echo "$OP_BODY" | codes_of)" "201/DISCREPANCIES_FOUND/EXECUTED_BUT_NOT_CONFIRMED,RESULT_DISPATCH_PARKED"
  expect_eq "сверка ничего не изменила" "$(bsql "select t.status||'/'||o.status||'/'||(select count(*) from task_result_state r where r.task_id = t.task_id) from task t join task_outbox o on o.task_id = t.task_id where t.task_id = '$bad_id'")" "$before_bad"
  operator_post "$b/api/operator/tasks/$miss_id/reconciliations" - -
  expect_eq "сверка: операции нет у эмулятора" "$OP_CODE/$(echo "$OP_BODY" | json_field status)/$(echo "$OP_BODY" | codes_of)" "201/DISCREPANCIES_FOUND/EXTERNAL_OPERATION_MISSING"
  expect_eq "снимки сверки сохранены" "$(bsql "select count(*) from task_reconciliation_run where task_id in ('$task_id','$bad_id','$miss_id')")" "3"
  expect_code 403 "initiator POST /api/operator/.../reconciliations" -u initiator:initiator-demo -X POST "$b/api/operator/tasks/$task_id/reconciliations"
  expect_code 401 "anonymous GET /api/operator/incidents" "$b/api/operator/incidents"
  set_plan "$e" '{"deliveryMode":"NORMAL","deliveryRemaining":0,"resultMode":"NORMAL","resultRemaining":0,"resultDelayMs":0}'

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
  expect_eq "таблица ext_operation в backend-db" "$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" \
    "select coalesce(to_regclass('public.ext_operation')::text, 'absent')")" "absent"
  expect_eq "таблица task в emulator-db" "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" \
    "select coalesce(to_regclass('public.task')::text, 'absent')")" "absent"

  step "7. Сохранность данных: restart и down/up без -v"
  local marker="verify-$(date -u +%Y%m%dT%H%M%SZ)"
  local b_installed e_installed
  b_installed="$(sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" "select installed_on from flyway_schema_history where version = '1'")"
  e_installed="$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" "select installed_on from flyway_schema_history where version = '1'")"
  sql backend-db "$BACKEND_DB_USER" "$BACKEND_DB_NAME" "create table if not exists verify_marker(v text primary key); insert into verify_marker values ('$marker')" >/dev/null
  sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" "insert into emulator_setting(setting_key, setting_value) values ('verify.marker', '$marker')" >/dev/null
  # Fault plan эмулятора (result-режим не влияет на доставку) и внешние операции должны пережить рестарт.
  curl -s -X PUT -H 'Content-Type: application/json' \
    -d '{"deliveryMode":"NORMAL","deliveryRemaining":0,"resultMode":"DELAYED","resultRemaining":9,"resultDelayMs":1500}' \
    "$e/api/control/fault-plan" >/dev/null
  local emu_query="select string_agg(o.business_key||':'||o.state||':'||(select count(*) from ext_execution x where x.business_key = o.business_key)||':'||(select count(*) from ext_delivery_attempt a where a.business_key = o.business_key), ',' order by o.business_key) from ext_operation o"
  local emu_state
  emu_state="$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" "$emu_query")"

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
  expect_eq "эмулятор: операции, исполнения и попытки после down/up" \
    "$(sql emulator-db "$EMULATOR_DB_USER" "$EMULATOR_DB_NAME" "$emu_query")" "$emu_state"
  local plan_after
  plan_after="$(curl -s "$e/api/control/fault-plan")"
  expect_eq "эмулятор: fault plan после down/up" \
    "$(echo "$plan_after" | json_field resultMode)/$(echo "$plan_after" | json_field resultRemaining)/$(echo "$plan_after" | json_field resultDelayMs)" \
    "DELAYED/9/1500"
  curl -s -X POST "$e/api/control/fault-plan/reset" >/dev/null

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
