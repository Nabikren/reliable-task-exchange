# Архитектура (этапы C01–C02)

Каркас состоит из двух независимых Spring Boot сервисов, React-интерфейса и двух PostgreSQL. Каждый
сервис владеет только своей БД и своей историей миграций Flyway. Взаимодействие между backend и эмулятором
в будущих задачах будет идти только по HTTP, никогда через общую БД.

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
    be -.->|"будущая доставка заданий (HTTP)"| em
    be -->|"JDBC, Flyway: demo_user, task, task_idempotency,<br/>task_audit_event, task_outbox"| bdb
    em -->|"JDBC, Flyway: emulator_setting"| edb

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
- Логи — структурированный JSON (встроенный structured logging Spring Boot, формат ECS по умолчанию).
- Время: колонки `timestamptz`, `hibernate.jdbc.time_zone=UTC`, JVM `-Duser.timezone=UTC`, `Clock.systemUTC()`.
  Enum и поля API — английские машинные коды; русские подписи живут только во frontend.

- C02: API заданий `/api/initiator/tasks` (создание, свои задания) и read-only `/api/operator/tasks`
  (все задания, состояние outbox, аудит). Ошибки — `application/problem+json` с полем `code`.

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

Worker доставки, попытки (`attempt_id`), входящие результаты и операторские действия появятся на
следующих этапах; на C02 outbox только наполняется.

### emulator

- Отдельный процесс, отдельный datasource, отдельная история Flyway.
- `GET /api/health`, `GET /api/settings` (только чтение конфигурации).
- `emulator_setting` — расширяемое хранилище «ключ — значение» для будущих fault modes. Заранее
  захардкоженных ответов и режимов сбоев нет.

### frontend

- React + TypeScript (strict) + Vite. Сборка в образе `node`, runtime — `nginx` без Node.
- Базовые URL API задаются при сборке через `VITE_BACKEND_BASE_URL` / `VITE_EMULATOR_BASE_URL`
  (по умолчанию относительные `/backend` и `/emulator`, их проксирует nginx; в dev — Vite).
- Адреса upstream для nginx задаются переменными окружения контейнера `BACKEND_UPSTREAM` / `EMULATOR_UPSTREAM`.

## Будущее развитие (вне C01–C02)

Worker доставки и inbox, fault modes эмулятора, reconciliation и операторские сценарии описаны в
[requirements.md](requirements.md) и [decisions.md](decisions.md) и добавляются следующими задачами.
