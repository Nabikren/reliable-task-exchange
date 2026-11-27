# Reliable Task Exchange

Веб-сервис для надёжного обмена заданиями с асинхронной внешней системой. Проект должен различать
доставку сообщения и фактическое исполнение бизнес-операции, переживать повторы, потерянные ответы,
задержанные результаты и перезапуски, а также давать оператору объяснимые средства восстановления.

## Статус

**Этап C02 — модель заданий, идемпотентное создание и аудит.** Поверх каркаса C01 (два Spring Boot
сервиса, React-интерфейс, две PostgreSQL) backend принимает задания инициатора: повтор HTTP-submit с тем же
`Idempotency-Key` не создаёт дубль, задание, запись идемпотентности, событие аудита и запись outbox будущей
доставки создаются одной транзакцией. Доставка во внешнюю систему ещё не реализована
(см. «Ограничения этапа C02»).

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
| 415 | `UNSUPPORTED_MEDIA_TYPE` | `Content-Type` не `application/json` |
| 500 | `INTERNAL_ERROR` | непредвиденная ошибка; транзакция откатывается целиком |
| 401 / 403 | — | нет аутентификации / не та роль; отвечает Spring Security, формат тела не является контрактом |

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
   по одной строке task/idempotency/audit/outbox), `restart` и `down`/`up` без `-v` с проверкой маркерных
   записей, неизменной истории Flyway и повтора submit после перезапуска. В конце проверочный стек удаляется
   вместе со своими volume; рабочий стек не затрагивается.

Тесты backend для C02 (`backend/src/test/java/.../task`):

| Тест | Что доказывает (на реальном PostgreSQL) |
|---|---|
| `TaskApiIT` | `201`/`Location`/владелец из auth; replay без новых строк; `409 IDEMPOTENCY_KEY_REUSED`; разные ключи → разные задания; область ключа по инициатору; валидация и границы длины; видимость только своих, чужое → `404`; `401`/`403`; read-only оператор и аудит; детерминированная пагинация; откат без частичных строк; UPDATE/DELETE/TRUNCATE аудита отвергаются БД |
| `TaskConcurrencyIT` | 16 одновременных HTTP-запросов с одним ключом → одно задание, один `business_key`, одна outbox-строка, одно `TASK_CREATED`; с разным payload — один `201` и `409` у остальных |
| `TaskRestartIT` | два независимых запуска приложения над одной БД: replay и конфликт после перезапуска |
| `TaskSchemaUpgradeIT` | `V2` применяется поверх схемы C01 (только `V1`) без изменения её данных и истории |
| `TaskInputValidatorTest`, `RequestFingerprintTest` | нормализация, границы, однозначность канонизации |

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
  `V2__tasks_idempotency_audit_outbox.sql`).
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

## Ограничения этапа C02

- Задания создаются и ставятся в outbox (`PENDING`), но **не доставляются**: worker доставки, попытки
  (`attempt_id`), повторы с backoff, входящие результаты (inbox), reconciliation и операторские действия
  («Считать выполненным», ручной повтор) — следующие этапы. Состояние нового задания всегда `PENDING_DELIVERY`.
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
