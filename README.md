# Reliable Task Exchange

Веб-сервис для надёжного обмена заданиями с асинхронной внешней системой. Проект должен различать
доставку сообщения и фактическое исполнение бизнес-операции, переживать повторы, потерянные ответы,
задержанные результаты и перезапуски, а также давать оператору объяснимые средства восстановления.

## Статус

**Этап C03 — outbox worker, попытки доставки и автоматические повторы.** Поверх каркаса C01 и модели
заданий C02 (идемпотентное создание, аудит, outbox в одной транзакции) backend умеет надёжно доставлять
задание во внешний HTTP-сервис: lease и `FOR UPDATE SKIP LOCKED`, новый `attempt_id` на каждую отправку,
бесконечные повторы временных ошибок с capped exponential backoff, parking содержательных отказов,
восстановление после падения и ручной повтор оператора. Эмулятор с контрактом доставки появится в C04,
поэтому в обычном Compose worker **выключен** (см. «Ограничения этапа C03»).

## Структура

- `backend/` — внутренний Spring Boot API (Java 21): роли, health, Flyway, в будущем — outbox/inbox и операторские операции;
- `emulator/` — отдельный Spring Boot эмулятор внешней системы с собственной PostgreSQL БД;
- `frontend/` — React + TypeScript + Vite, интерфейсы инициатора и оператора;
- `performance/` — заготовка нагрузочных сценариев k6;
- `scripts/` — воспроизводимые проверки: `verify.ps1` (Windows) и `verify.sh` (POSIX);
- `docs/` — производная спецификация, решения и [архитектура](docs/architecture.md);
- `pom.xml`, `mvnw`, `mvnw.cmd`, `.mvn/` — корневой multi-module Maven project и Maven Wrapper;
- `docker-compose.yml`, `.env.example` — локальный стек.

## Требования окружения

| Что | Версия | Зачем |
|---|---|---|
| Docker Engine / Docker Desktop | 24+ (проверено на 28.4) | сборка и запуск всего стека |
| Docker Compose v2 | 2.20+ (проверено на 2.39) | `up --wait` |
| Git | любой современный | checkout |
| Node.js (необязательно) | 22.13+ | локальная разработка frontend; без него проверки используют контейнер `node:22` |
| JDK (необязательно) | 21 | локальная разработка; **не требуется** — Maven работает в контейнере JDK 21 или через `mvnw` с локальным JDK 21 |

Свободные порты по умолчанию: `3000`, `8080`, `8081` (меняются в `.env`).

Maven Wrapper проверяет SHA-256 дистрибутива Maven (`.mvn/wrapper/maven-wrapper.properties`). Сумма
зафиксирована для `.zip`, поэтому при локальном запуске `./mvnw` на Linux/macOS нужен `unzip` (без него
wrapper скачивает `.tar.gz`, и проверка не проходит). В Docker-сборке и в `scripts/verify.*` `unzip`
устанавливается автоматически; `mvnw.cmd` на Windows всегда использует `.zip`.

## Запуск с нуля

```bash
git clone <repo> reliable-task-exchange && cd reliable-task-exchange
cp .env.example .env              # Windows: Copy-Item .env.example .env (шаг необязателен)
docker compose up -d --build --wait
```

`--wait` дожидается healthcheck всех пяти контейнеров: `backend-db`, `emulator-db`, `backend`, `emulator`,
`frontend`. Без `.env` Compose использует те же значения по умолчанию, что и в `.env.example`.

## Адреса сервисов

| Сервис | Адрес |
|---|---|
| Интерфейс | http://localhost:3000 |
| Backend health | http://localhost:8080/api/health |
| Backend Actuator | http://localhost:8080/actuator/health |
| Emulator health | http://localhost:8081/api/health |
| Emulator settings | http://localhost:8081/api/settings |

Базы данных наружу не публикуются. Доступ для диагностики:

```bash
docker compose exec backend-db  psql -U backend  -d backend
docker compose exec emulator-db psql -U emulator -d emulator
```

## Тестовые доступы

Демонстрационные пользователи создаются миграцией `V1` (только BCrypt-хеши, реальных данных нет) и
принимаются, только если `RTE_DEMO_USERS_ENABLED=true` (в `.env.example` и Compose — `true`, в
`application.yml` по умолчанию — `false`).

| Логин | Пароль | Роль |
|---|---|---|
| `initiator` | `initiator-demo` | `INITIATOR` |
| `operator` | `operator-demo` | `OPERATOR` |

Это демо-пароли для локального стенда, а не секреты. Проверка ролей на сервере (HTTP Basic):

```bash
curl -u initiator:initiator-demo http://localhost:8080/api/initiator/access-probe   # 200  (демо-учётка, gitleaks:allow)
curl -u initiator:initiator-demo http://localhost:8080/api/operator/access-probe    # 403  (демо-учётка, gitleaks:allow)
curl -u operator:operator-demo   http://localhost:8080/api/operator/access-probe    # 200  (демо-учётка, gitleaks:allow)
curl                             http://localhost:8080/api/me                       # 401
```

## API заданий (C02)

Аутентификация — HTTP Basic (демо-учётки выше). Поля и значения enum — английские машинные коды.

| Метод и путь | Роль | Назначение |
|---|---|---|
| `POST /api/initiator/tasks` | `INITIATOR` | создать задание (обязателен заголовок `Idempotency-Key`) |
| `GET /api/initiator/tasks?page=0&size=20` | `INITIATOR` | только собственные задания |
| `GET /api/initiator/tasks/{taskId}` | `INITIATOR` | собственное задание; чужое или несуществующее — `404` |
| `GET /api/operator/tasks?page=0&size=20` | `OPERATOR` | все задания (read-only) с `businessKey` и владельцем |
| `GET /api/operator/tasks/{taskId}` | `OPERATOR` | карточка задания и состояние записи outbox (`delivery`) |
| `GET /api/operator/tasks/{taskId}/audit` | `OPERATOR` | события аудита в порядке записи |
| `GET /api/operator/tasks/{taskId}/attempts` | `OPERATOR` | история попыток доставки (C03) |
| `POST /api/operator/tasks/{taskId}/retry` | `OPERATOR` | ручной повтор доставки (C03; обязателен `Idempotency-Key`) |

Аноним получает `401`, чужая роль — `403` (оператор не может создавать задания, инициатор не видит
`/api/operator/**`).

### Создание и повтор

```bash
KEY=$(uuidgen)   # PowerShell: $KEY = [guid]::NewGuid()
AUTH=initiator:initiator-demo   # демо-учётка, gitleaks:allow
curl -i -u "$AUTH" -H "Idempotency-Key: $KEY" -H 'Content-Type: application/json' \
  -d '{"title":"Сверить остатки","description":"Склад №3"}' \
  http://localhost:8080/api/initiator/tasks        # 201 Created
# тот же ключ и то же содержимое -> 200 OK, Idempotent-Replayed: true, то же taskId
# тот же ключ и другое содержимое -> 409, code = IDEMPOTENCY_KEY_REUSED
# другой ключ и то же содержимое -> 201, новое задание
```

Ответ создания и повтора:

```http
HTTP/1.1 201 Created            (повтор: 200 OK)
Location: http://localhost:8080/api/initiator/tasks/7d0c…
Idempotent-Replayed: false      (повтор: true)

{"replayed": false,
 "task": {"taskId": "7d0c…", "title": "Сверить остатки", "description": "Склад №3",
          "status": "PENDING_DELIVERY", "createdAt": "2026-11-27T09:00:00.123456Z", "updatedAt": "…"}}
```

Правила:

- `Idempotency-Key` принадлежит инициатору: тот же текст ключа у другого инициатора — независимый ключ.
  После обрезки пробелов — 1..128 символов видимого ASCII (`0x21..0x7E`), например UUID. Полный ключ не
  пишется в логи и аудит (только 16-символьная SHA-256 ссылка).
- Содержимое повтора сравнивается после нормализации: Unicode NFC, CRLF/CR → LF, обрезка пробелов по краям.
  Отпечаток — SHA-256 версионированной канонизации (`rte.task.create.v1`) с префиксами длины полей.
- `title` — 1..200 символов (Unicode code points), без управляющих символов; `description` — 1..4000,
  допустимы переводы строк и табуляция. Строка только из пробелов недопустима.
- Владелец — только аутентифицированный пользователь; `initiatorId`, `taskId` и прочие лишние поля тела
  игнорируются.
- `task_id` и `business_key` — разные случайные UUID; `business_key` виден только оператору.
  `attempt_id` появится вместе с доставкой.
- Новое задание имеет состояние `PENDING_DELIVERY`: принято системой и ожидает доставки, не выполнено.
- Данные и результат повтора хранятся в PostgreSQL и переживают перезапуск.

### Списки

`page` (с 0, по умолчанию 0) и `size` (1..100, по умолчанию 20). Сортировка детерминирована:
`createdAt desc, taskId desc`. Ответ: `{"items": […], "page": 0, "size": 20, "totalItems": 23, "totalPages": 2}`.

```bash
curl -u initiator:initiator-demo 'http://localhost:8080/api/initiator/tasks?page=0&size=20'   # gitleaks:allow
curl -u operator:operator-demo   http://localhost:8080/api/operator/tasks/<taskId>/audit      # gitleaks:allow
```

### Ошибки

Формат — `application/problem+json` (RFC 9457) с полями `code` и, для валидации, `errors`:

```json
{"type": "about:blank", "title": "Bad Request", "status": 400, "detail": "Request validation failed",
 "code": "VALIDATION_FAILED",
 "errors": [{"field": "Idempotency-Key", "code": "REQUIRED", "message": "Header is required"}]}
```

| HTTP | `code` | Когда |
|---|---|---|
| 400 | `VALIDATION_FAILED` | поля `errors[].code`: `REQUIRED`, `BLANK`, `TOO_LONG`, `INVALID_CHARACTERS`, `OUT_OF_RANGE`, `INVALID_FORMAT` |
| 400 | `MALFORMED_REQUEST` | тело — не JSON ожидаемой формы |
| 404 | `TASK_NOT_FOUND` | задания нет или оно принадлежит другому инициатору |
| 409 | `IDEMPOTENCY_KEY_REUSED` | тот же ключ того же инициатора с другим нормализованным содержимым |
| 409 | `OPERATOR_ACTION_KEY_REUSED` | тот же ключ того же оператора для другого задания или с другой причиной |
| 409 | `DELIVERY_IN_PROGRESS` | ручной повтор во время выполняющейся попытки доставки |
| 409 | `DELIVERY_ALREADY_ACCEPTED` | ручной повтор после подтверждённого приёма внешним сервисом |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | `Content-Type` не `application/json` |
| 500 | `INTERNAL_ERROR` | непредвиденная ошибка; транзакция откатывается целиком |
| 401 / 403 | — | нет аутентификации / не та роль; отвечает Spring Security, формат тела не является контрактом |

## Доставка во внешний сервис (C03)

Контракт, который обязан реализовать внешний сервис (и эмулятор C04): [docs/external-api.md](docs/external-api.md).
Кратко: `POST /api/external/tasks` с `schemaVersion`, `taskId`, `businessKey`, `attemptId`, `title`,
`description`; успех — только `202` с `{"accepted": true, "businessKey": …, "attemptId": …}` текущей попытки.

### Состояния

| Задание (`status`) | Outbox (`delivery.status`) | Значение |
|---|---|---|
| `PENDING_DELIVERY` | `PENDING` / `IN_PROGRESS` | ожидает отправки, отправляется или повторяется после временной ошибки |
| `DELIVERY_ACCEPTED` | `ACKNOWLEDGED` | внешний сервис подтвердил **приём**; это не выполнение и не попадает в отчёт о выполнении |
| `DELIVERY_PROBLEM` | `PARKED` | содержательный отказ или нарушение протокола; нужен оператор |

### Повторы

- Отказ/таймаут соединения, `408`, `425`, `429`, `5xx`, таймаут ответа и обрыв после отправки — автоматический
  повтор **без лимита числа попыток**: задержка `min(cap, base·2^(n−1))`, уменьшенная jitter до `jitter-ratio`.
- `400`, `409`, `422` и любые нарушения контракта (не `202`, пустое/неразбираемое тело, чужие
  `businessKey`/`attemptId`) — parking без автоматических повторов.
- Каждая фактическая отправка — новая строка попытки и новый `attemptId`; `businessKey` один на все попытки.
- Если процесс упал во время попытки, после истечения lease попытка становится `ABANDONED_UNKNOWN`, запись
  возвращается в очередь и отправляется снова с новым `attemptId`. `ACKNOWLEDGED` не переотправляется никогда.

### Ручной повтор

```bash
OP=operator:operator-demo   # демо-учётка, gitleaks:allow
curl -i -u "$OP" -H "Idempotency-Key: $(uuidgen)" -H 'Content-Type: application/json'   -d '{"reason":"Партнёр исправил справочник"}'   http://localhost:8080/api/operator/tasks/<taskId>/retry      # 202 Accepted
curl -u "$OP" http://localhost:8080/api/operator/tasks/<taskId>/attempts
```

- Только `OPERATOR`; причина обязательна (1..500 символов после обрезки, переводы строк допустимы).
- `Idempotency-Key` — отдельная от создания заданий область `(оператор, ключ)`. Повтор того же ключа и той же
  причины — `200` с `Idempotent-Replayed: true`, без второго аудита и второй смены состояния; тот же ключ с
  другой причиной или для другого задания — `409 OPERATOR_ACTION_KEY_REUSED`.
- `PARKED` или `PENDING` → запись доступна немедленно, следующая попытка помечается `MANUAL`, в аудите
  `MANUAL_RETRY_REQUESTED` с оператором и причиной. Сам запрос оператора HTTP не выполняет — это делает worker.
- `IN_PROGRESS` → `409 DELIVERY_IN_PROGRESS`; `ACKNOWLEDGED` → `409 DELIVERY_ALREADY_ACCEPTED`; ничего не меняется
  и не сохраняется.
- Ответ: `{"replayed": false, "taskId": …, "previousStatus": "PARKED", "scheduledStatus": "PENDING", "scheduledAt": …}`.

История попыток содержит номер, `attemptId`, `trigger` (`AUTOMATIC`/`MANUAL`), исход, worker, время,
HTTP-статус и машинный код ошибки — без lease token, payload, заголовков и тела ответа.

### Конфигурация worker

Все настройки — переменные `RTE_*`, секретов нет. Длительности — `500ms`, `5s`, `1m` или ISO-8601.

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `RTE_DELIVERY_ENABLED` | `false` | запуск фонового worker (в Compose — `false` до C04) |
| `RTE_DELIVERY_EXTERNAL_BASE_URL` | `http://localhost:8081` (Compose: `http://emulator:8081`) | базовый URL внешнего сервиса, без учётных данных |
| `RTE_DELIVERY_WORKER_ID` | имя хоста + суффикс | владелец lease в БД и попытках |
| `RTE_DELIVERY_POLL_INTERVAL` | `1s` | пауза между тиками |
| `RTE_DELIVERY_BATCH_SIZE` | `10` | максимум записей за тик (1..1000) |
| `RTE_DELIVERY_LEASE_DURATION` | `30s` | срок lease; должен превышать connect + request timeout + 2 с |
| `RTE_DELIVERY_CONNECT_TIMEOUT` | `2s` | таймаут соединения |
| `RTE_DELIVERY_REQUEST_TIMEOUT` | `10s` | таймаут ответа; весь обмен вместе с телом ограничен connect + request |
| `RTE_DELIVERY_BACKOFF_BASE` | `1s` | первая задержка повтора |
| `RTE_DELIVERY_BACKOFF_CAP` | `5m` | максимальная задержка |
| `RTE_DELIVERY_BACKOFF_JITTER_RATIO` | `0.5` | доля случайного уменьшения задержки (0..1) |
| `RTE_LOG_FORMAT` | `ecs` | формат структурированных логов (`ecs`, `logstash`, `gelf`); общая `LOG_FORMAT` не читается |

## Тесты и проверки

Полная проверка одной командой (нужен только Docker):

```powershell
# Windows
powershell -ExecutionPolicy Bypass -File scripts\verify.ps1
```

```bash
# Linux / macOS / WSL / Git Bash
scripts/verify.sh
```

Шаги можно запускать по отдельности: `scripts/verify.sh maven frontend` или в PowerShell
`powershell -ExecutionPolicy Bypass -Command "& .\scripts\verify.ps1 -Steps maven,frontend"`
(при запуске через `-File` список шагов не разбивается на элементы — используйте `-Command`).

1. `config` — `docker compose config -q`;
2. `maven` — `mvnw verify`: unit/web-slice тесты (Surefire) и Testcontainers-тесты на реальном
   PostgreSQL 17 для каждой БД (Failsafe, `*IT`). Без локального JDK 21 выполняется в контейнере
   `eclipse-temurin:21` с доступом к Docker socket;
3. `frontend` — `npm ci`, `npm run typecheck`, `npm test`, `npm run build`;
4. `stack` — чистый `build`/`up` в **отдельном** Compose-проекте `rte-verify` (порты 13000/18080/18081,
   собственные volume), health всех сервисов и прокси frontend, серверная проверка ролей, изоляция БД
   (сеть, роли, таблицы), HTTP-smoke создания задания (`201` → повтор `200` → другой payload `409`,
   по одной строке task/idempotency/audit/outbox; worker выключен — попыток доставки нет, история попыток
   доступна оператору), `restart` и `down`/`up` без `-v` с проверкой маркерных
   записей, неизменной истории Flyway и повтора submit после перезапуска. В конце проверочный стек удаляется
   вместе со своими volume; рабочий стек не затрагивается.

Тесты заданий C02 (`backend/src/test/java/.../task`):

| Тест | Что доказывает (на реальном PostgreSQL) |
|---|---|
| `TaskApiIT` | `201`/`Location`/владелец из auth; replay без новых строк; `409 IDEMPOTENCY_KEY_REUSED`; разные ключи → разные задания; область ключа по инициатору; валидация и границы длины; видимость только своих, чужое → `404`; `401`/`403`; read-only оператор и аудит; детерминированная пагинация; откат без частичных строк; UPDATE/DELETE/TRUNCATE аудита отвергаются БД |
| `TaskConcurrencyIT` | 16 одновременных HTTP-запросов с одним ключом → одно задание, один `business_key`, одна outbox-строка, одно `TASK_CREATED`; с разным payload — один `201` и `409` у остальных |
| `TaskRestartIT` | два независимых запуска приложения над одной БД: replay и конфликт после перезапуска |
| `TaskSchemaUpgradeIT` | `V2` применяется поверх схемы C01 (только `V1`) без изменения её данных и истории |
| `TaskInputValidatorTest`, `RequestFingerprintTest` | нормализация, границы, однозначность канонизации |

Тесты доставки C03 (`backend/src/test/java/.../delivery`) — реальный PostgreSQL, настоящий локальный HTTP-сервер
(`ExternalServiceStub` на JDK `HttpServer`), управляемые часы и детерминированный jitter, без реальных ожиданий
retry:

| Тест | Что доказывает |
|---|---|
| `DeliveryWorkerIT` | `202` → одна попытка, `ACKNOWLEDGED`/`DELIVERY_ACCEPTED`, payload с новым `attemptId` и стабильными ключами; 15 временных ошибок (`500/429/503/408/425`) без parking с backoff 1, 2, 4 … 60 с (cap); connect failure; потерянный ответ и таймаут → `UNKNOWN` и новая попытка; `400/409/422` паркуются навсегда; пустой/битый/чужой `202` и `200`/`404` не становятся успехом; два worker отправляют 12 записей ровно по одному разу; истёкшая lease → `ABANDONED_UNKNOWN` и новый `attemptId`; устаревшее завершение не трогает новую lease и итог; сбой транзакции завершения не даёт ложного подтверждения; неизменность попыток в БД |
| `ManualRetryIT` | ручной повтор из `PARKED` и `PENDING`, actor/причина в аудите, попытка `MANUAL` с новым ID; идемпотентность ключа, `OPERATOR_ACTION_KEY_REUSED`, 10 одновременных кликов → одно изменение; `409` для `IN_PROGRESS`/`ACKNOWLEDGED`; `401`/`403` и валидация; история попыток упорядочена и без чувствительных полей |
| `DeliveryRestartIT` | расписание повтора и история попыток переживают полный перезапуск приложения (запуск с `LOG_FORMAT=json`) |
| `DeliverySchemaUpgradeIT` | `V3` поверх реальной `V1+V2` с существующими task/outbox/audit строками и новые ограничения |
| `RetryBackoffTest`, `NamespacedConfigurationTest` | backoff на ранних и огромных номерах, cap и jitter; только `RTE_LOG_FORMAT`/`RTE_DELIVERY_*`, worker выключен по умолчанию, небезопасные настройки отвергаются |

Внешняя переменная `LOG_FORMAT` проекту безразлична: `scripts/verify.*` специально выставляют `LOG_FORMAT=json`
на весь прогон Maven и Compose.

Только backend: `mvnw.cmd -pl backend -am verify` (Windows) / `./mvnw -pl backend -am verify`.

Лог каждого запуска — `.verify/verify-<UTC>.log`, итог — `.verify/last-result.txt`.

Отдельные команды для разработки:

```bash
./mvnw test                  # быстрые тесты без Docker (нужен JDK 21)
./mvnw verify                # + Testcontainers (нужен Docker)
cd frontend && npm ci && npm run typecheck && npm test && npm run build
npm run dev                  # Vite dev server :5173, проксирует /backend и /emulator на :8080/:8081
```

## Миграции

- Flyway применяется автоматически при старте каждого сервиса, каждый — к своей БД и со своей
  `flyway_schema_history`.
- backend: `backend/src/main/resources/db/migration` (`V1__demo_users.sql`,
  `V2__tasks_idempotency_audit_outbox.sql`, `V3__delivery_worker_attempts.sql`).
- emulator: `emulator/src/main/resources/db/migration` (`V1__emulator_settings.sql`).
- Новые изменения — только новыми файлами `V<N>__<описание>.sql`; применённые миграции не редактируются.
- Hibernate работает в режиме `ddl-auto=validate`: схема меняется только миграциями.
- Применённые версии: `select version, description, success from flyway_schema_history;`.

## Остановка стека

```bash
docker compose stop        # остановить контейнеры
docker compose down        # удалить контейнеры и сети; данные БД в volume сохраняются
docker compose up -d --wait   # повторный запуск с теми же данными
```

`docker compose down -v` **удаляет** volume `backend-db-data` и `emulator-db-data` со всеми данными.
Используйте только для намеренного сброса.

## Ограничения этапа C03

- Эмулятор ещё не реализует `POST /api/external/tasks` (этап C04), поэтому в обычном Compose
  `RTE_DELIVERY_ENABLED=false`: задания остаются `PENDING_DELIVERY`, попыток нет. Worker проверен
  интеграционными тестами против настоящего локального HTTP-сервера; включать его в Compose до C04 не нужно —
  запросы получат `404` и запись будет запаркована как протокольная ошибка.
- Входящие результаты исполнения (inbox), reconciliation и «Считать выполненным» — следующие этапы;
  `DELIVERY_ACCEPTED` — только подтверждение приёма.
- `Retry-After` внешнего сервиса не учитывается: задержку определяет собственный backoff.
- Владелец задания привязан к `demo_user`; реальная схема пользователей появится вместе со способом входа.
- Записи идемпотентности хранятся бессрочно (политика срока хранения ключей не определена).
- Списки используют offset-пагинацию: детерминирована при неизменных данных; при одновременных вставках
  новые задания сдвигают страницы (keyset-пагинация — при необходимости на этапе производительности).
- Frontend не показывает задания: API доступен через HTTP (curl, тесты).
- Эмулятор не имеет fault modes и бизнес-исполнения; есть только сохраняемая конфигурация.
- Разделы UI «Мои задания» и «Оператор» — заготовки без данных; вход в UI не реализован.
- Аутентификация — демонстрационная HTTP Basic для серверной проверки ролей; способ входа для UI
  будет выбран вместе с пользовательскими сценариями.
- Эмулятор не защищён аутентификацией (внутренний стенд); сетевой доступ ограничен Compose.
- Playwright E2E и k6-сценарии ещё не добавлены (`performance/` — заготовка).
- Docker-образы собираются без запуска тестов; тесты — отдельный шаг `scripts/verify.*`.

## Требования

Публичная производная спецификация находится в [docs/requirements.md](docs/requirements.md),
решения — в [docs/decisions.md](docs/decisions.md), архитектура — в [docs/architecture.md](docs/architecture.md).
Спецификация написана для проекта заново и не содержит пользовательскую переписку.

## Конфиденциальность

Секреты, локальные данные, исходные сообщения пользователя и метаданные агентских сессий не должны
попадать в Git-репозиторий. Очищенный архив агентских сессий готовится и передаётся отдельно.
