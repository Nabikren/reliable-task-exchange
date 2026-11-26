# Архитектура (этап C01)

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
    be -->|"JDBC, Flyway: demo_user"| bdb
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

## Будущее развитие (вне C01)

Outbox/inbox, worker доставки, fault modes эмулятора, reconciliation и операторские сценарии описаны в
[requirements.md](requirements.md) и [decisions.md](decisions.md) и добавляются следующими задачами.
