# Архитектура (этапы C01–C07)

Каркас состоит из двух независимых Spring Boot сервисов, React-интерфейса и двух PostgreSQL. Каждый
сервис владеет только своей БД и своей историей миграций Flyway. Взаимодействие между backend и эмулятором
идёт только по HTTP (доставка заданий, callback результатов, сверка через diagnostics API), никогда через общую БД.

## Компоненты

```mermaid
flowchart LR
    user([Пользователь<br/>браузер])

    subgraph integration["Сеть integration (HTTP)"]
        fe["frontend<br/>nginx + React SPA<br/>:3000 → :80"]
        be["backend<br/>Spring Boot (Java 21)<br/>:8080"]
        em["emulator<br/>Spring Boot (Java 21)<br/>:8081"]
    end

    subgraph bdata["Сеть backend-data (internal)"]
        bdb[("backend-db<br/>PostgreSQL 17<br/>volume backend-db-data")]
    end

    subgraph edata["Сеть emulator-data (internal)"]
        edb[("emulator-db<br/>PostgreSQL 17<br/>volume emulator-db-data")]
    end

    user -->|"/"| fe
    fe -->|"/backend/* → proxy"| be
    fe -->|"/emulator/* → proxy"| em
    be -->|"доставка POST /api/external/tasks (HTTP)"| em
    em -.->|"результаты POST /api/external/results<br/>(C05)"| be
    be -->|"JDBC, Flyway: demo_user, task, task_idempotency,<br/>task_audit_event, task_outbox,<br/>task_delivery_attempt, task_operator_action"| bdb
    em -->|"JDBC, Flyway: emulator_setting, ext_operation,<br/>ext_delivery_attempt, ext_execution, ext_result_*"| edb

    be x--x|"нет сети и нет учётных данных"| edb
    em x--x|"нет сети и нет учётных данных"| bdb
```

## Граница двух БД

| | backend-db | emulator-db |
|---|---|---|
| Владелец | только `backend` | только `emulator` |
| Docker-сеть | `backend-data` (`internal: true`) | `emulator-data` (`internal: true`) |
| Пользователь/БД | `BACKEND_DB_USER` / `BACKEND_DB_NAME` | `EMULATOR_DB_USER` / `EMULATOR_DB_NAME` |
| Миграции | `backend/src/main/resources/db/migration` | `emulator/src/main/resources/db/migration` |
| История Flyway | собственная `flyway_schema_history` | собственная `flyway_schema_history` |
| Volume | `backend-db-data` | `emulator-db-data` |
| Порт наружу | не публикуется | не публикуется |

Граница проверяется на трёх уровнях:

1. **Сеть.** Контейнер `backend` не входит в `emulator-data` и не может даже разрешить имя `emulator-db`
   (и наоборот). Сети данных помечены `internal`, порты БД на хост не публикуются.
2. **Учётные данные.** В каждой БД есть только собственная роль; роли соседнего сервиса не существует.
3. **Схема.** Testcontainers-тесты (`BackendMigrationIT`, `EmulatorMigrationIT`) проверяют, что в каждой схеме
   есть только собственные таблицы. `scripts/verify.*` повторяют эти проверки на поднятом Compose-стеке.

## Сервисы

### backend

- Spring Web MVC, Spring Data JPA, Bean Validation, Spring Security, Flyway, Actuator.
- `GET /api/health` — публичный, проверяет собственную БД (`select 1`), `503` при недоступности.
- `GET /actuator/health` — стандартный health Actuator (используется для диагностики).
- Роли `INITIATOR` и `OPERATOR` проверяются сервером: `/api/initiator/**` и `/api/operator/**`.
  На этапе C01 — stateless HTTP Basic по BCrypt-хешам из таблицы `demo_user`. Демо-учётки работают
  только при явном `RTE_DEMO_USERS_ENABLED=true` (по умолчанию выключены).
- Логи — структурированный JSON (встроенный structured logging Spring Boot, формат ECS по умолчанию;
  переопределяется только `RTE_LOG_FORMAT`, общая переменная `LOG_FORMAT` не читается).
- Время: колонки `timestamptz`, `hibernate.jdbc.time_zone=UTC`, JVM `-Duser.timezone=UTC`, `Clock.systemUTC()`.
  Enum и поля API — английские машинные коды; русские подписи живут только во frontend.

- C02: API заданий `/api/initiator/tasks` (создание, свои задания) и read-only `/api/operator/tasks`
  (все задания, состояние outbox, аудит). Ошибки — `application/problem+json` с полем `code`.
- C03: outbox worker доставки во внешний сервис, история попыток `/api/operator/tasks/{id}/attempts` и
  ручной повтор `/api/operator/tasks/{id}/retry` (см. «Доставка outbox»).

### Данные заданий backend (C02, миграция `V2`)

```mermaid
erDiagram
    demo_user ||--o{ task : "initiator_id"
    task ||--|| task_idempotency : "task_id + initiator_id"
    task ||--|{ task_audit_event : "task_id"
    task ||--|| task_outbox : "task_id + business_key"
```

| Таблица | Назначение | Ключевые ограничения и индексы |
|---|---|---|
| `task` | задание: `task_id`, отдельный `business_key`, владелец, нормализованные `title`/`description`, `status`, `created_at`/`updated_at` | PK `task_id`; unique `business_key`; check `task_id <> business_key`, обрезанные непустые поля, `status in ('PENDING_DELIVERY')`; индексы `(initiator_id, created_at desc, task_id desc)` и `(created_at desc, task_id desc)` |
| `task_idempotency` | `(initiator_id, idempotency_key)` → `task_id`, `fingerprint_version`, `request_fingerprint` | PK `(initiator_id, idempotency_key)`; unique `task_id`; FK `(task_id, initiator_id)` → `task` **deferrable initially deferred** |
| `task_audit_event` | append-only аудит: `event_id` (identity, порядок), `event_type`, actor, `occurred_at`, `details jsonb` | триггеры запрещают `UPDATE`/`DELETE`/`TRUNCATE`; unique `TASK_CREATED` на задание; индекс `(task_id, event_id)` |
| `task_outbox` | будущая доставка: `task_id`, `business_key`, `message_type`, `schema_version`, `payload jsonb`, `status`, `available_at` | unique `task_id`; FK `(task_id, business_key)` → `task`; `status in ('PENDING')`; частичный индекс `(available_at, outbox_id) where status = 'PENDING'` |

Все отметки времени — `timestamptz`, формируются `Clock.systemUTC()` и усекаются до микросекунд (точность
PostgreSQL), поэтому ответ создания совпадает с последующим чтением.

### Транзакционная граница создания

Один вызов `TaskService.create` — одна транзакция PostgreSQL (READ COMMITTED) без сетевых вызовов:

1. `insert into task_idempotency ... on conflict (initiator_id, idempotency_key) do nothing` — захват ключа.
   Если строка уже есть (или её только что зафиксировал параллельный запрос — PostgreSQL дожидается его
   commit), читается сохранённый отпечаток: совпал → **replay** (`200`, без записи), не совпал →
   `409 IDEMPOTENCY_KEY_REUSED`.
2. `insert into task` (`PENDING_DELIVERY`, новые случайные `task_id` и `business_key`).
3. `insert into task_audit_event` (`TASK_CREATED`, actor — аутентифицированный инициатор, в `details` — только
   короткая ссылка на ключ и версия отпечатка).
4. `insert into task_outbox` (`PENDING`, `available_at = created_at`, payload схемы v1 собирается из строки task).
5. Commit; отложенный FK проверяет связь ключа с заданием. Любая ошибка откатывает все четыре записи —
   ключ не «сгорает».

Создание задания ничего не отправляет: доставку выполняет worker (ниже).

### Доставка outbox (C03, миграция `V3`)

Контракт внешнего сервиса — [external-api.md](external-api.md). Решения — ADR-009 в [decisions.md](decisions.md).

```mermaid
stateDiagram-v2
    [*] --> PENDING: создание задания (C02)
    PENDING --> IN_PROGRESS: claim (lease token, owner, deadline) + новая попытка
    IN_PROGRESS --> ACKNOWLEDGED: корректный 202 (CAS)
    IN_PROGRESS --> PENDING: временная / UNKNOWN ошибка, available_at = now + backoff (CAS)
    IN_PROGRESS --> PARKED: 400/409/422 или нарушение протокола (CAS)
    IN_PROGRESS --> PENDING: lease истекла → попытка ABANDONED_UNKNOWN
    PARKED --> PENDING: ручной повтор оператора (MANUAL)
    PENDING --> PENDING: ручной повтор — available_at = now
    ACKNOWLEDGED --> [*]
```

| Outbox | Задание | Смысл |
|---|---|---|
| `PENDING`, `IN_PROGRESS` | `PENDING_DELIVERY` | ожидание, отправка или повтор после временной ошибки |
| `ACKNOWLEDGED` | `DELIVERY_ACCEPTED` | внешний сервис подтвердил приём (не исполнение) |
| `PARKED` | `DELIVERY_PROBLEM` | нужен оператор |

Новые таблицы и поля:

- `task_outbox`: `lease_token` (unique), `locked_by`, `locked_until`, `attempt_count`, `manual_retry_pending`,
  `last_error_code`/`last_error_detail` (код и короткое описание backend, не тело ответа), `acknowledged_at`,
  `updated_at`. Check-ограничения: lease полная ровно в `IN_PROGRESS`; `acknowledged_at` ровно в `ACKNOWLEDGED`.
  Индексы: готовые `(available_at, outbox_id) where PENDING`, истёкшие lease `(locked_until, outbox_id) where IN_PROGRESS`.
- `task_delivery_attempt`: `attempt_id` (PK), `outbox_id`, `task_id`+`business_key` (FK на `task`),
  `attempt_number` (unique в задании), `trigger_type` `AUTOMATIC|MANUAL`, `outcome`, `lease_token` (unique),
  `worker_id`, `started_at`/`finished_at`, `http_status`, `error_code`/`error_detail`. Не более одной
  открытой попытки на outbox (частичный unique). Триггер разрешает только однократное завершение
  `IN_PROGRESS → итог`, не меняя идентичность; `DELETE`/`TRUNCATE` запрещены.
- `task_operator_action`: `(operator_id, idempotency_key)` → задание, отпечаток (задание + причина),
  причина, предыдущее состояние, время.
- `task_audit_event`: события `DELIVERY_ATTEMPT_STARTED`, `DELIVERY_ACKNOWLEDGED`, `DELIVERY_RETRY_SCHEDULED`,
  `DELIVERY_PARKED`, `DELIVERY_LEASE_RECOVERED` (actor `SYSTEM`) и `MANUAL_RETRY_REQUESTED` (actor — оператор).

#### Транзакционные границы worker

Один тик `DeliveryWorker` (без собственной транзакции):

1. **Восстановление** (транзакция): `IN_PROGRESS` с `locked_until < now` → `for update skip locked`; открытая
   попытка этой lease → `ABANDONED_UNKNOWN`; outbox → `PENDING`, `available_at = now + backoff`; аудит
   `DELIVERY_LEASE_RECOVERED`.
2. **Захват одной записи** (транзакция): `PENDING` с `available_at <= now`, `order by available_at, outbox_id
   limit 1 for update skip locked`; outbox → `IN_PROGRESS` с новым `lease_token`, `locked_by`,
   `locked_until = now + lease`; новая попытка (новый `attempt_id`, номер `attempt_count + 1`,
   `MANUAL`, если был запрошен ручной повтор); аудит `DELIVERY_ATTEMPT_STARTED`. Commit.
3. **HTTP-вызов вне транзакции.** Весь обмен, включая чтение тела ответа, ограничен deadline
   `connect + request`; по его истечении exchange отменяется. Lease должна превышать deadline + 2 с —
   проверяется при старте.
4. **Завершение** (транзакция): `update task_outbox … where outbox_id = ? and lease_token = ? and status =
   'IN_PROGRESS'` — 0 строк означает устаревшую lease, транзакция откатывается без изменений; иначе попытка
   получает итог, задание — статус, пишется аудит.
5. Повторять 2–4, пока не обработано `batch-size` записей или нет готовых.

Захват по одной записи держит lease ровно на один HTTP-вызов. Несколько экземпляров backend безопасны:
`SKIP LOCKED` не даёт двум worker взять одну строку, CAS не даёт устаревшему ответу что-то переписать.
Ручной повтор берёт `select … for update` той же строки outbox, поэтому сериализуется с захватом.

Планировщик (`DeliveryScheduler`) — один поток с фиксированной паузой `poll-interval`; при остановке
приложения текущая запись дорабатывается (HTTP ограничен таймаутами), новые тики не стартуют. Создаётся только
при `RTE_DELIVERY_ENABLED=true`.

### emulator (C04, миграция `V2` эмулятора)

Отдельный процесс, отдельный datasource, отдельная история Flyway. Реализует контракт
[external-api.md](external-api.md), исполняет каждый `businessKey` не более одного раза, воспроизводит сбои и
формирует результаты ([result-api.md](result-api.md)). Решения — ADR-010.

```mermaid
stateDiagram-v2
    [*] --> ACCEPTED: POST /api/external/tasks (транзакция приёма, 202)
    ACCEPTED --> EXECUTED: исполнитель (отдельная транзакция: ext_execution + result outbox)
    EXECUTED --> EXECUTED: новый attemptId того же businessKey — новая попытка, без исполнения
```

| Таблица | Назначение |
|---|---|
| `ext_operation` | внешняя операция: `business_key` (PK), `task_id`, данные, отпечаток, `state` `ACCEPTED`/`EXECUTED`, `accepted_at`, `executed_at`, зафиксированный result plan |
| `ext_delivery_attempt` | все принятые `attempt_id` (PK), порядок приёма `accept_seq`, `response_disposition` `ACK_SENT`/`RESPONSE_LOST`; append-only |
| `ext_execution` | факт исполнения; `unique(business_key)` — источник истины `executionCount`; append-only |
| `ext_ingress_event` | журнал каждого распознанного входа, включая отказы до принятия, конфликты и невалидные запросы; append-only |
| `ext_fault_plan` | одна строка: delivery- и result-режимы с конечными счётчиками, задержка, `version` |
| `ext_result_message` | логические сообщения результата (`message_id`, статус, `external_created_at`); append-only |
| `ext_result_dispatch` | result outbox: отправки сообщений (`dispatch_seq` задаёт порядок), lease, `due_at`; `PENDING`/`IN_PROGRESS`/`DELIVERED`/`PARKED` (V3: `parked_at`, обязательный `last_error_code`) |
| `ext_result_send_attempt` | история HTTP-отправок результата: `DELIVERED`/`FAILED`/`REJECTED`/`ABANDONED`; допускается только одно завершение открытой попытки |

Транзакционные границы:

1. **Приём** (одна транзакция, без исполнения и сети): read-only проверка идентичности (известный `attemptId`
   с другим содержимым → `409 ATTEMPT_ID_CONFLICT`, известный `businessKey` с другим `taskId`/данными →
   `409 BUSINESS_KEY_CONFLICT`) → расход delivery-fault → для отклоняющего режима повторная проверка
   идентичности при заблокированной строке плана и отказ до принятия (`503`/`422`, событие журнала) либо
   `insert ext_operation … on conflict do nothing` / проверка `taskId` и отпечатка → `insert ext_delivery_attempt
   … on conflict do nothing` / проверка повтора → событие журнала. Для новой операции в той же транзакции
   фиксируется result plan. Конфликт никогда не маскируется fault и не тратит его: конфликт или гонка вставки
   откатывают всё (в том числе расход fault), гонка повторяется один раз и даёт `202` или `409` (C04R1).
2. **Исполнение** (отдельная транзакция): `select … for update skip locked` готовой операции → `insert
   ext_execution` → `ACCEPTED → EXECUTED` → сообщения и отправки result outbox. Фоновый исполнитель — один поток
   (`RTE_EMULATOR_EXECUTION_POLL_INTERVAL`, 500 мс). Падение до commit откатывает всё; операция остаётся ACCEPTED.
3. **Потеря ответа** (`LOSE_RESPONSE_AFTER_EXECUTION`): после commit приёма — исполнение отдельной транзакцией
   в обработчике запроса, затем ответ не отправляется (запрос удерживается `RTE_EMULATOR_LOSE_RESPONSE_HOLD`).
4. **Отправка результата** (worker; в Compose включён с C05): короткая транзакция захвата отправки (`for update skip
   locked`, lease, открытая попытка) → HTTP вне транзакции (deadline `connect + request`) → CAS-завершение по
   `dispatch_id + lease_token`. `2xx` → `DELIVERED`; временный сбой (`408`/`425`/`429`/`5xx`, таймаут,
   обрыв) → `PENDING` с backoff без лимита; постоянный/протокольный отказ (прочие статусы) → терминальное
   `PARKED`, следующие отправки операции ждут (цепочка блокируется); истёкшая lease → попытка `ABANDONED`.
   Устаревшая lease не может ни завершить, ни припарковать новую попытку.

API (все — локальный демо-стенд, без аутентификации; в Compose все host-порты, включая frontend-proxy
`/emulator/*`, по умолчанию привязаны к `127.0.0.1` через `RTE_HOST_BIND_ADDRESS`):

- `POST /api/external/tasks` — контракт v1;
- `GET|PUT /api/control/fault-plan`, `POST /api/control/fault-plan/reset` — сценарий сбоев;
- `GET /api/diagnostics/operations[?taskId=&page=&size=]`, `/operations/{businessKey}`,
  `/operations/{businessKey}/execution-count`, `/execution-count?taskId=`, `/summary`, `/ingress` — read-only
  диагностика (страницы 1..100, детерминированная сортировка);
- `GET /api/health`, `GET /api/settings` — без изменений.

### Inbox результатов, инциденты и сверка (C05, миграция `V4`)

Три независимых понятия хранятся раздельно и не выводятся друг из друга:

| Понятие | Хранение | Кто меняет |
|---|---|---|
| доставка задания | `task.status`, `task_outbox`, `task_delivery_attempt` (C03) | worker, ручной повтор |
| фактическое исполнение | `task_result_state.confirmed_*` | только валидный входящий `COMPLETED` |
| операционный инцидент | `task_incident` (поколения) | запаркованная доставка открывает (кроме уже подтверждённого задания); принятая доставка, подтверждённое исполнение (`EXECUTION_CONFIRMED`) или оператор закрывает |

| Таблица | Назначение |
|---|---|
| `task_result_receipt` | append-only журнал каждого HTTP-вызова callback: `arrival_seq` (sequence, берётся первым действием транзакции), тело или префикс, SHA-256, исход, извлечённые поля |
| `task_result_message` | логическое сообщение: `UNIQUE(message_id)`, канонический отпечаток, `created_by_arrival_seq` (V5: receipt, создавший строку; самое раннее получение — min `arrival_seq` вхождений); append-only |
| `task_result_state` | проекция результата: текущее принятое сообщение (наибольший `arrival_seq` среди валидных вхождений, включая точные дубли) и монотонное подтверждение; CAS по `version`, триггер запрещает откат текущего сообщения и снятие подтверждения; V5 — FK `current/confirmed_arrival_seq` на receipt |
| `task_incident` | операционные инциденты: `OPEN` → `RESOLVED_WITHOUT_RESULT`/`AUTO_CLOSED`; не более одного открытого на задание; новое поколение после закрытия |
| `task_operator_action` | общий реестр ключей `(operator, Idempotency-Key)` для ручного повтора и закрытия |
| `task_reconciliation_run` | append-only снимки сверки: локальный снимок, выжимка ответа эмулятора, расхождения |

```mermaid
flowchart LR
    E[emulator result sender] -->|POST /api/external/results| C[raw body, <= 16 KiB + 1]
    C --> T1["транзакция: arrival_seq -> advisory lock(messageId) -> lock task"]
    T1 --> R[(task_result_receipt)]
    T1 -->|новый messageId| M[(task_result_message)]
    M --> S[(task_result_state: current по arrival_seq, confirmed монотонно)]
    W[delivery worker] -->|PARKED| I[(task_incident OPEN)]
    O[operator] -->|resolve-without-result| I
    O -->|reconciliations| RC[ReconciliationService]
    RC -->|GET /api/diagnostics/operations/bk| D[emulator diagnostics]
    RC --> RR[(task_reconciliation_run)]
```

Порядок блокировок — outbox → задание → инцидент (ручной повтор, завершение попытки worker, закрытие
оператором); приём результата берёт advisory-блокировку `messageId` и затем строку задания. Все гонки
сериализует PostgreSQL, не JVM.

Сверка: короткая read-only транзакция локального снимка уровня `REPEATABLE READ` (все SELECT видят один
MVCC-снимок PostgreSQL, взятый первым запросом; локальная сторона согласована на момент `startedAt`) → HTTP к
diagnostics API эмулятора вне транзакции (две системы общей распределённой транзакции не имеют)
(deadline `connect + request`, предел тела) → сравнение → короткая транзакция сохранения снимка и аудита.
Ничего не исправляет; 404, таймаут и некорректный ответ — явные исходы.

### frontend (C06)

- React 19 + TypeScript (strict) + Vite, без UI-фреймворка и без библиотеки маршрутизации. Сборка в образе `node`,
  runtime — `nginx` без Node.
- Базовые URL API задаются при сборке через `VITE_BACKEND_BASE_URL` / `VITE_EMULATOR_BASE_URL`
  (по умолчанию относительные `/backend` и `/emulator`, их проксирует nginx; в dev — Vite).
- Адреса upstream для nginx задаются переменными окружения контейнера `BACKEND_UPSTREAM` / `EMULATOR_UPSTREAM`.
- Маршрутизация — hash (`#/tasks/<id>`, `#/operator/tasks/<id>`): адрес не уходит на сервер, nginx отдаёт
  `index.html`, deep-link и перезагрузка работают на любом экране (после входа).
- `api/client.ts` — типизированный клиент: `Authorization` из памяти, `credentials: 'omit'`, один deadline на весь обмен (соединение, заголовки и полное чтение тела) и внешняя отмена,
  разбор `application/problem+json` (`status`, `code`, `detail`, `errors`). Ошибки нормализуются в
  `http` / `network` / `timeout` / `aborted`; `network`, `timeout` и `502/503/504` считаются **неизвестным
  исходом** изменяющего запроса.
- `auth/AuthContext.tsx` — вход через `GET /api/me` с введёнными учётными данными; роли — из ответа. Basic-заголовок
  хранится только в ref/state React; 401 на любой аутентифицированный запрос текущего сеанса завершает сессию
  (поздний 401 прошлого сеанса игнорируется). Авторизацию по-прежнему выполняет backend; UI лишь не показывает чужие
  разделы.
- `hooks/useIdempotentAction.ts` — одно намерение = один `Idempotency-Key` до окончательного исхода: синхронная
  защита от двойного клика, сохранение key + нормализованного payload при неизвестном исходе, явный отказ перед
  новым намерением. Используется для создания задания, ручного повтора и закрытия без результата.
- `hooks/useAsync.ts` — чтение с AbortController на каждый запуск: устаревшие ответы и ответы после размонтирования
  отбрасываются; карточка оператора грузит шесть источников независимо.
- `hooks/usePagedList.ts` (C07) — атомарная пагинация: номер страницы, строки и totals на экране всегда из одного
  принятого ответа (`state.data.page`); запрошенная страница показывается отдельно («Загружается страница N…»),
  ошибка перехода предлагает повтор именно этой страницы или откат; переходы считаются от запрошенной страницы,
  устаревшие ответы отбрасываются.
- Фокус (C07): `components/Dialog.tsx` задаёт начальный фокус явной политикой (`'title'` по умолчанию, ref на
  конкретный контрол или `'first'`), не порядком кнопок; деструктивное закрытие без результата открывается с фокусом
  на «Отмена». Кнопки обновления/повтора и отправки не становятся нативно `disabled` во время запроса
  (`aria-disabled` + `aria-busy` + защита в обработчике), поэтому фокус не уходит в `BODY`; после создания задания
  фокус — на заголовке результата.
- Выход (C07): явный «Выйти» заменяет текущий маршрут нейтральным `#/` (`replaceRoute`), и следующий вход начинается
  со стартового раздела роли; deep-link до первого входа и адрес при истечении сеанса (`401`) сохраняются.
- Карточка оператора (C07): порядок DOM — «Кратко» → «Действия» → подробности → попытки/журнал → сверки; на
  desktop те же блоки раскладываются grid-областями, порядок чтения и Tab не меняется.
- Переносы (C07): обычный текст переносится по словам (`overflow-wrap: break-word`); перенос в любом месте — только
  для машинных значений (`code`, `.break`, `.wrap-anywhere`, снимки JSON) и названий-ссылок в списках; в узких
  колонках факты перестраиваются «термин над значением» (container query).
- Health-опрос: каждый запрос ограничен собственным deadline (5 с, включая тело) → `UNREACHABLE`; следующий опрос
  планируется только после завершения предыдущего, размонтирование отменяет текущий и не планирует новый. Индикатор
  health — обычный текст без `role=status`/`aria-live` (время проверки не объявляется каждые 15 с); отдельный
  скрытый live-region объявляет только смену состояния сервиса (недоступен / снова работает), один раз на переход.
- `i18n/labels.ts` — русские подписи всех машинных кодов, типизированные как полные `Record` по спискам кодов
  backend (пропуск — ошибка компиляции); неизвестный код → «Неизвестное состояние (CODE)».

### E2E (C06)

Playwright (Chromium) запускается `frontend/e2e/run-e2e.mjs` против отдельного Compose-проекта `rte-e2e`
(свои порты и volume, health с deadline, логи при ошибке, `down -v` своего проекта в `finally`). Тесты ходят в
настоящие frontend/backend/emulator и две PostgreSQL; проверки состояния — через их HTTP API (включая независимый
`executionCount` эмулятора). Вмешательства в транспорт браузера: обрыв ответа на уже обработанный backend запрос
создания (C06) и задержка/обрыв ответа **чтения** списка в регрессиях пагинации и фокуса (C07, `page.route`).
Ответы backend не подменяются.

### Нагрузка (C07)

`performance/run-perf.ps1` поднимает отдельный Compose-проект `rte-perf` и запускает k6 контейнером `grafana/k6`
в его сети (k6 обращается к backend напрямую по имени сервиса). Профили: registry/ingress (5000 заданий, 20 VU,
worker выключен), проверка реестра и перезапуск, drain через worker и эмулятор, чтение 20 VU. Методика, окружение и
фактические числа — [performance.md](performance.md).

## Будущее развитие

Массовая сверка, keyset-пагинация и политика хранения журналов не реализованы (см. ограничения в README).
