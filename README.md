# Reliable Task Exchange

Веб-сервис для надёжного обмена заданиями с асинхронной внешней системой. Проект должен различать
доставку сообщения и фактическое исполнение бизнес-операции, переживать повторы, потерянные ответы,
задержанные результаты и перезапуски, а также давать оператору объяснимые средства восстановления.

## Статус

**Этап C01 — воспроизводимый каркас.** Два независимых Spring Boot сервиса, React-интерфейс и две
PostgreSQL БД собираются, мигрируют, проходят базовые тесты и поднимаются одной командой.
Бизнес-обмен заданиями ещё не реализован (см. «Ограничения этапа C01»).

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

Шаги (можно запускать по отдельности: `-Steps maven,frontend` / `scripts/verify.sh maven frontend`):

1. `config` — `docker compose config -q`;
2. `maven` — `mvnw verify`: unit/web-slice тесты (Surefire) и Testcontainers smoke-тесты на реальном
   PostgreSQL 17 для каждой БД (Failsafe, `*IT`). Без локального JDK 21 выполняется в контейнере
   `eclipse-temurin:21` с доступом к Docker socket;
3. `frontend` — `npm ci`, `npm run typecheck`, `npm test`, `npm run build`;
4. `stack` — чистый `build`/`up` в **отдельном** Compose-проекте `rte-verify` (порты 13000/18080/18081,
   собственные volume), health всех сервисов и прокси frontend, серверная проверка ролей, изоляция БД
   (сеть, роли, таблицы), `restart` и `down`/`up` без `-v` с проверкой маркерных записей и неизменной
   истории Flyway. В конце проверочный стек удаляется вместе со своими volume; рабочий стек не затрагивается.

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
- backend: `backend/src/main/resources/db/migration` (`V1__demo_users.sql`).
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

## Ограничения этапа C01

- Бизнес-обмен (создание заданий, outbox/inbox, доставка, результаты, reconciliation) не реализован.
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
