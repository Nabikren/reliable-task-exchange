# Reliable Task Exchange

Веб-сервис для надёжного обмена заданиями с асинхронной внешней системой. Проект должен различать
доставку сообщения и фактическое исполнение бизнес-операции, переживать повторы, потерянные ответы,
задержанные результаты и перезапуски, а также давать оператору объяснимые средства восстановления.

## Статус

**Этап C07 — исправления независимой приёмки G03, нагрузочный прогон 5000 / 20 и release-документация.**
Безопасный фокус деструктивного диалога (двойной Enter ничего не закрывает), атомарная пагинация, сброс маршрута
при выходе, стабильный фокус, health без речевого шума, переносы без разрыва обычных слов и приоритет действий
оператора на телефоне — с поведенческими регрессиями (Vitest и Playwright). Воспроизводимый k6-прогон на отдельном
Compose-стеке: [docs/performance.md](docs/performance.md). Маршрут проверки: [docs/demo-scenarios.md](docs/demo-scenarios.md).

**Этап C06 — русский веб-интерфейс инициатора и оператора + Playwright E2E.** Инициатор входит, создаёт задание
без риска двойной отправки (один `Idempotency-Key` на намерение, безопасный повтор при неизвестном исходе) и видит
честный бизнес-исход и отчёт выполненных; оператор разбирает очередь проблем, видит попытки, результат, инциденты,
журнал и сверки, делает ручной повтор, закрытие без результата и сверку. Playwright проверяет ключевые сценарии на
настоящем изолированном Compose-стеке.

**Этап C05 — inbox результатов, подтверждённое исполнение, операторское закрытие и сверка.** Backend
принимает результаты эмулятора (`POST /api/external/results`), хранит каждый вызов, определяет текущее сообщение
по порядку получения и монотонно подтверждает исполнение только валидным `COMPLETED`; инициатор видит простой
бизнес-исход и отчёт выполненных, оператор — очередь инцидентов, закрытие без результата и сверку с эмулятором
через его API. **Подтверждение доставки ≠ исполнение; операторское закрытие ≠ исполнение.**

Этап C04 (+ коррекция C04R1) — сохраняемый эмулятор внешней системы. Поверх C01–C03 (идемпотентное создание заданий,
outbox worker с lease, новым `attempt_id` на каждую отправку и бесконечными повторами) эмулятор стал
самостоятельным внешним сервисом со своей PostgreSQL: принимает задания по контракту v1, отделяет принятие от
фактического исполнения, исполняет каждый `businessKey` не более одного раза, детерминированно воспроизводит
сбои и сохраняет результаты. В обычном Compose включены и доставка, и отправка результатов (C05). C04R1: конфликт идентичности не маскируется
fault, постоянный отказ получателя результата терминален (`PARKED`), таймауты callback классифицируются точно,
а опубликованные порты стенда по умолчанию слушают только `127.0.0.1`.

## Структура

- `backend/` — внутренний Spring Boot API (Java 21): REST API инициатора и оператора с серверной проверкой ролей,
  идемпотентный реестр заданий, outbox-доставка во внешний сервис, inbox результатов, инциденты, ручной повтор,
  закрытие без результата, сверка и append-only аудит; PostgreSQL и миграции Flyway;
- `emulator/` — отдельный Spring Boot эмулятор внешней системы с собственной PostgreSQL БД;
- `frontend/` — React + TypeScript + Vite, интерфейсы инициатора и оператора;
- `performance/` — k6-сценарии и PowerShell-runner нагрузочного прогона 5000 / 20 ([README](performance/README.md));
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
| Node.js (необязательно) | 22.13+ | локальная разработка frontend и Playwright E2E; без него `scripts/verify.*` используют контейнер `node:22` |
| JDK (необязательно) | 21 | локальная разработка; **не требуется** — Maven работает в контейнере JDK 21 или через `mvnw` с локальным JDK 21 |

Свободные порты по умолчанию: `3000`, `8080`, `8081` (меняются в `.env`). Изолированные проверочные стеки
используют свои: `rte-verify` — 13000/18080/18081, `rte-e2e` — 23000/28080/28081, `rte-perf` — 24000/29080/29081.
Для нагрузочного runner нужен PowerShell 7+ (`pwsh`); k6 запускается контейнером.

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

**Только локальная машина по умолчанию.** Порты frontend, backend и emulator публикуются на
`RTE_HOST_BIND_ADDRESS` (по умолчанию `127.0.0.1`): control/diagnostics API эмулятора не аутентифицирован и
доступен также через frontend-proxy `/emulator/*`, поэтому привязка общая для всех трёх портов. Для
осознанного LAN-демо:

```bash
RTE_HOST_BIND_ADDRESS=0.0.0.0 docker compose up -d --wait   # ВНИМАНИЕ: любой узел сети сможет менять fault plan
```

Связь контейнеров между собой (по именам сервисов) от этой настройки не зависит.

## Адреса сервисов

| Сервис | Адрес |
|---|---|
| Интерфейс | http://localhost:3000 |
| Backend health | http://localhost:8080/api/health |
| Backend Actuator | http://localhost:8080/actuator/health |
| Emulator health | http://localhost:8081/api/health |
| Emulator settings | http://localhost:8081/api/settings |
| Emulator fault plan (демо) | http://localhost:8081/api/control/fault-plan |
| Emulator diagnostics | http://localhost:8081/api/diagnostics/summary |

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

Это демо-пароли для локального стенда, а не секреты. **Выключение демо-пользователей:** `RTE_DEMO_USERS_ENABLED=false`
в `.env` и `docker compose up -d --wait` — backend перестанет принимать эти учётки (вход в UI и API вернёт `401`);
другого способа входа в демо-версии нет. Проверка ролей на сервере (HTTP Basic):

```bash
curl -u initiator:initiator-demo http://localhost:8080/api/initiator/access-probe   # 200  (демо-учётка, gitleaks:allow)
curl -u initiator:initiator-demo http://localhost:8080/api/operator/access-probe    # 403  (демо-учётка, gitleaks:allow)
curl -u operator:operator-demo   http://localhost:8080/api/operator/access-probe    # 200  (демо-учётка, gitleaks:allow)
curl                             http://localhost:8080/api/me                       # 401
```

## Веб-интерфейс (C06)

Интерфейс на русском: http://localhost:3000 (в Compose — nginx со статикой и прокси `/backend`, `/emulator`).
Работает только с настоящими backend и эмулятором, без mock API.

**Вход.** Собственный экран входа поверх stateless HTTP Basic: логин и пароль уходят только в заголовке
`Authorization` к `GET /api/me`, роль берётся из ответа сервера (выбрать её нельзя). На экране входа есть кнопки
«Заполнить: Инициатор / Оператор» — они только подставляют публичные демо-учётки из таблицы выше и работают лишь на
локальном демо-стенде. Индикаторы health сервисов видны без входа.

**Хранение учётных данных.** Логин, пароль и Basic-заголовок живут только в памяти текущей вкладки React: не в
localStorage/sessionStorage, не в cookies, не в URL и не в логах. После перезагрузки страницы нужен повторный вход;
«Выйти» очищает состояние и поля. `401` после входа завершает локальную сессию с сообщением «Сеанс завершён»,
`403` показывается как отсутствие прав, отсутствие ответа — как «Нет связи с сервером» (не путается с 4xx/5xx).
Это ограничение демо-стенда: Basic без cookie/JWT, только локально.

### Экраны

| Роль | Экран | Что показывает |
|---|---|---|
| Инициатор | «Мои задания» (`#/tasks`) | свои задания, новые сверху, бизнес-статус, пагинация |
| Инициатор | «Создать задание» (`#/tasks/new`) | форма с проверкой длины и счётчиками; безопасный повтор отправки |
| Инициатор | карточка (`#/tasks/<id>`) | исход простыми словами; автообновление, пока задание в работе |
| Инициатор | «Отчёт выполненных» (`#/report`) | только подтверждённые внешней системой результаты |
| Оператор | «Очередь проблем» (`#/operator/incidents`) | открытые инциденты, старые первыми (стартовый экран) |
| Оператор | «Все задания» (`#/operator/tasks`) | все задания с бизнес-, delivery- и incident-состоянием |
| Оператор | карточка (`#/operator/tasks/<id>`) | задание и доставка, подтверждённый и текущий результат, инциденты, попытки, журнал событий, история сверок (каждая секция грузится и обновляется независимо) и действия |
| Оператор | «Журнал результатов» (`#/operator/receipts`) | входящие callback без тела запроса |

Hash-маршруты: любой экран открывается по прямой ссылке и после перезагрузки (после входа). Явный «Выйти» сбрасывает
адрес на нейтральный `#/`, и следующий пользователь попадает на стартовый раздел своей роли; прямая ссылка до первого
входа и адрес при истечении сеанса (`401`) сохраняются.

Пагинация атомарна: номер страницы, строки и «Всего» на экране — из одного ответа сервера; во время перехода
показывается «Загружается страница N…», ошибка перехода предлагает повторить именно эту страницу или остаться на
текущей. Карточка оператора начинается с блока «Кратко» и «Действия»; попытки, журнал и сверки — ниже.

### Что означают статусы

| `businessStatus` | Инициатор видит | Смысл |
|---|---|---|
| `IN_PROGRESS` | «В работе» (+ «Ожидает передачи» или «Принято внешней системой, ожидается результат») | приём внешней системой (`DELIVERY_ACCEPTED`) — **не выполнение** |
| `ACTION_REQUIRED` | «Возникла проблема, её разбирает оператор» | без технических деталей доставки |
| `COMPLETED` | «Выполнено», зелёная отметка, время подтверждения и результат | только при `executionConfirmed=true` (валидный внешний `COMPLETED`) |
| `CLOSED_WITHOUT_RESULT` | «Проблема закрыта без подтверждения результата» (предупреждение) | не успех, в отчёт выполненных не попадает |

Неизвестный код показывается как «Неизвестное состояние (CODE)» и не ломает страницу.

### Идемпотентность в интерфейсе

Одно осознанное намерение (создание, ручной повтор, закрытие без результата) получает один `Idempotency-Key`
(UUID) до окончательного исхода. Двойной клик не отправляет второй запрос. Если ответ не получен (обрыв, таймаут,
`502/503/504` прокси), форма не очищается и блокируется, показывается «Результат отправки неизвестен» и кнопка
«Повторить ту же отправку» с тем же ключом и тем же нормализованным содержимым — второе задание не появится
(`200` + пометка «Задание уже было создано»). Изменить данные можно только после явного отказа от восстановления;
следующая отправка — новое намерение с новым ключом.

### Действия оператора

- **Ручной повтор** — причина обязательна; только планирует новую попытку доставки того же задания (новый
  `attemptId`), не создаёт задание и не подтверждает выполнение.
- **Закрыть инцидент без результата** — только для открытого инцидента без подтверждённого исполнения; причина и
  подтверждение в диалоге с предупреждением, что внешний результат не создаётся и в отчёт задание не попадёт.
  Начальный фокус диалога — «Отмена»: Enter, открывший диалог, и повторный Enter ничего не отправляют;
  подтверждение — только явным выбором кнопки.
- **Сверить с внешней системой** — read-only сверка: «Совпадает», «Найдены расхождения» (списком по-русски) или
  «Ошибка сверки»; ничего не исправляет.

На `409` интерфейс не показывает успех: переводит код (например, «Внешняя система уже приняла доставку — повтор не
нужен»), обновляет карточку и показывает только допустимые действия.

### Демо-сценарий

1. Войдите как инициатор, создайте задание: «В работе» → через несколько секунд «Выполнено» (эмулятор исполнил
   задание и прислал `COMPLETED`); задание появилось в «Отчёте выполненных».
2. Включите отказ эмулятора для следующего задания:
   `curl -s -X PUT http://localhost:8081/api/control/fault-plan -H 'Content-Type: application/json' -d '{"deliveryMode":"CONTENT_REJECTED","deliveryRemaining":1,"resultMode":"NORMAL","resultRemaining":0}'`
   и создайте ещё одно задание — у инициатора «Возникла проблема».
3. Войдите как оператор (в другом окне): задание в «Очереди проблем». В карточке видны попытка с отказом,
   инцидент и журнал. Укажите причину и запланируйте ручной повтор — появится попытка «Ручной повтор», задание
   станет «Выполнено», а `executionCount` эмулятора останется 1. Либо закройте инцидент без результата — инициатор
   увидит «Проблема закрыта без подтверждения результата».
4. «Сверить с внешней системой» — снимок сохраняется в истории сверок карточки.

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
  `attempt_id` создания нет: он присваивается каждой попытке доставки (см. «Доставка во внешний сервис»).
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
| `RTE_DELIVERY_ENABLED` | `false` | запуск фонового worker (в Compose — `true`: доставка в эмулятор) |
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

## Эмулятор внешней системы (C04)

Эмулятор реализует [контракт доставки](docs/external-api.md) и формирует результаты по
[callback-контракту C05](docs/result-api.md). Важно различать:

| Событие | Где видно | Что означает |
|---|---|---|
| HTTP-попытка | `GET /api/diagnostics/ingress` | любой распознанный запрос, включая отказы до принятия |
| Принятие | `attempts` операции, ответ `202` | операция/попытка сохранены; это ещё не исполнение |
| Фактическое исполнение | `executionCount` | `ACCEPTED → EXECUTED` отдельной транзакцией, не более одного раза на `businessKey` |
| Result message | `messages`, `dispatches` операции | сохранённый результат и история его отправок |

### Независимая проверка числа исполнений

```bash
# по taskId из backend (источник истины — БД эмулятора, не backend)
curl -s "http://localhost:8081/api/diagnostics/execution-count?taskId=<taskId>"
# {"businessKey":"…","taskId":"…","state":"EXECUTED","executionCount":1,"attemptCount":2}
curl -s http://localhost:8081/api/diagnostics/operations/<businessKey>     # попытки, сообщения, отправки
curl -s http://localhost:8081/api/diagnostics/summary                       # maxExecutionsPerBusinessKey = 1
docker compose exec emulator-db psql -U emulator -d emulator \
  -c "select business_key, count(*) from ext_execution group by business_key having count(*) > 1"   # пусто
```

### Демо-сценарии сбоев (control API — только локальный стенд, без аутентификации)

План конечный: режим действует на следующие `N` подходящих запросов (или операций), затем сам возвращается к
`NORMAL`. Состояние хранится в БД эмулятора и переживает рестарт.

```bash
E=http://localhost:8081/api/control/fault-plan
curl -s $E                                                    # текущий план
curl -s -X PUT $E -H 'Content-Type: application/json' -d \
  '{"deliveryMode":"LOSE_RESPONSE_AFTER_EXECUTION","deliveryRemaining":1,"resultMode":"NORMAL","resultRemaining":0,"resultDelayMs":0}'
curl -s -X POST $E/reset                                      # NORMAL
```

| `deliveryMode` | Поведение | Что видно в backend |
|---|---|---|
| `NORMAL` | `202`, затем исполнение | `DELIVERY_ACCEPTED` |
| `UNAVAILABLE` | `503 SERVICE_UNAVAILABLE` до принятия | повтор с backoff |
| `TEMPORARY_ERROR` | `503 TEMPORARY_ERROR` до принятия | повтор с backoff |
| `CONTENT_REJECTED` | `422` до принятия | `DELIVERY_PROBLEM` (parking) |
| `LOSE_RESPONSE_AFTER_EXECUTION` | принятие и **фактическое исполнение**, затем ответ не отправляется | `UNKNOWN` → повтор с новым `attemptId` → `202`, `executionCount` остаётся `1` |

`resultMode` (`NORMAL`, `DELAYED` + `resultDelayMs`, `DUPLICATE`, `OLD_AFTER_NEW`, `MALFORMED`) фиксируется для
операции в момент принятия — см. [result-api.md](docs/result-api.md). `PUT` заменяет план целиком; необязательный
`expectedVersion` даёт compare-and-set (`409 FAULT_PLAN_VERSION_CONFLICT`).

### Настройки эмулятора

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `RTE_EMULATOR_EXECUTION_ENABLED` | `true` | фоновое исполнение принятых операций |
| `RTE_EMULATOR_EXECUTION_POLL_INTERVAL` / `_BATCH_SIZE` | `500ms` / `20` | частота и пакет исполнителя |
| `RTE_EMULATOR_LOSE_RESPONSE_HOLD` | `20s` | удержание запроса без ответа (больше таймаута backend) |
| `RTE_EMULATOR_RESULTS_ENABLED` | `false` (Compose: `true`) | отправка результатов в backend |
| `RTE_EMULATOR_RESULTS_CALLBACK_BASE_URL` | `http://localhost:8080` (Compose: `http://backend:8080`) | получатель результатов |
| `RTE_EMULATOR_RESULTS_CONNECT_TIMEOUT` / `_REQUEST_TIMEOUT` | `2s` / `5s` | таймауты отправки результата |
| `RTE_EMULATOR_RESULTS_BACKOFF_BASE` / `_CAP` | `1s` / `1m` | повторы временных сбоев отправки (без лимита); постоянный отказ (`3xx`, `4xx` кроме `408`/`425`/`429`) → `PARKED` без повторов |
| `RTE_HOST_BIND_ADDRESS` (Compose) | `127.0.0.1` | адрес хоста для портов frontend/backend/emulator; `0.0.0.0` — LAN-демо без аутентификации |

## Результаты, отчёт, инциденты и сверка (C05)

Нормальный поток: инициатор создаёт задание → worker доставляет (`DELIVERY_ACCEPTED` — только приём) → эмулятор
исполняет → result sender эмулятора вызывает `POST /api/external/results` → backend подтверждает исполнение →
задание `COMPLETED` в бизнес-статусе и в отчёте выполненных. Контракт callback и коды ответов —
[result-api.md](docs/result-api.md), все эндпоинты — [external-api.md](docs/external-api.md).

```bash
B=http://localhost:8080
curl -s -u initiator:initiator-demo $B/api/initiator/tasks/<taskId>          # businessStatus, executionConfirmed (gitleaks:allow)
curl -s -u initiator:initiator-demo "$B/api/initiator/reports/completed?size=20"   # только подтверждённые (gitleaks:allow)
curl -s -u operator:operator-demo   $B/api/operator/tasks/<taskId>/result     # доставка, текущее/подтверждённое, receipts (gitleaks:allow)
curl -s -u operator:operator-demo   "$B/api/operator/result-receipts?size=20" # все вызовы callback, без тела (gitleaks:allow)
curl -s -u operator:operator-demo   $B/api/operator/incidents                  # очередь внимания (gitleaks:allow)
R='{"reason":"Партнёр подтвердил вне системы"}'
curl -s -u operator:operator-demo -X POST -H 'Idempotency-Key: close-1' -H 'Content-Type: application/json' -d "$R" $B/api/operator/tasks/<taskId>/resolve-without-result  # gitleaks:allow
curl -s -u operator:operator-demo -X POST $B/api/operator/tasks/<taskId>/reconciliations   # снимок сверки (gitleaks:allow)
```

| `businessStatus` | Когда |
|---|---|
| `IN_PROGRESS` | доставляется, принято внешней системой или ожидает результата (в том числе после позднего `STARTED`) |
| `ACTION_REQUIRED` | открыт операционный инцидент (запаркованная доставка) |
| `COMPLETED` | получен валидный внешний `COMPLETED` — единственное основание для отчёта выполненных |
| `CLOSED_WITHOUT_RESULT` | оператор закрыл инцидент без внешнего результата; исполнение **не** подтверждено |

- Точный дубль результата с наибольшим порядком получения становится текущим вхождением, но не повторяет
  бизнес-факт; подтверждённый `COMPLETED` закрывает открытый инцидент (`AUTO_CLOSED`/`EXECUTION_CONFIRMED`).
- Закрытие без результата: только `OPERATOR`, причина 1..500 символов, идемпотентность по `Idempotency-Key`,
  автор/время/причина/состояния/ссылка на ключ — в аудите. Задание исчезает из очереди, но не попадает в отчёт;
  поздний настоящий `COMPLETED` затем подтверждает исполнение. Ручной повтор C03 остаётся доступным; новая
  проблема после закрытия открывает инцидент нового поколения.
- Сверка читает `GET /api/diagnostics/operations/{businessKey}` эмулятора (таймауты и предел тела —
  `RTE_RECONCILIATION_*`; локальный снимок — одна транзакция `REPEATABLE READ`), сравнивает идентичность, `attemptId`, внешний `executionCount`, подтверждение и
  состояние отправки результата и сохраняет неизменяемый снимок со статусом `MATCHED`/`DISCREPANCIES_FOUND`/
  `EXTERNAL_UNAVAILABLE`. Коды расхождений: `EXTERNAL_OPERATION_MISSING`, `BUSINESS_KEY_MISMATCH`,
  `TASK_ID_MISMATCH`, `ACKNOWLEDGED_ATTEMPT_MISSING_EXTERNALLY`, `EXTERNAL_ATTEMPT_UNKNOWN_TO_BACKEND`,
  `EXECUTION_COUNT_ANOMALY`, `CONFIRMED_WITHOUT_EXTERNAL_EXECUTION`, `EXECUTED_BUT_NOT_CONFIRMED`,
  `RESULT_DISPATCH_PARKED`, `RESULT_DISPATCH_PENDING`, `ACCEPTED_EXTERNALLY_DELIVERY_NOT_ACKNOWLEDGED`.
  Сверка **ничего не исправляет**.

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `RTE_RESULTS_MAX_BODY_BYTES` / `_STORED_PREFIX_BYTES` | `16384` / `1024` | предел тела callback и сохраняемый префикс oversized-тела |
| `RTE_RECONCILIATION_EMULATOR_BASE_URL` | `http://localhost:8081` (Compose: `http://emulator:8081`) | diagnostics API эмулятора, без учётных данных |
| `RTE_RECONCILIATION_CONNECT_TIMEOUT` / `_REQUEST_TIMEOUT` | `2s` / `5s` | весь обмен ограничен connect + request |
| `RTE_RECONCILIATION_MAX_RESPONSE_BYTES` | `262144` | предел тела ответа diagnostics |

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

1. `config` — `docker compose config -q` и проверка `HostIp` всех трёх опубликованных портов: по умолчанию
   `127.0.0.1`, при `RTE_HOST_BIND_ADDRESS=0.0.0.0` — `0.0.0.0`;
2. `maven` — `mvnw verify`: unit/web-slice тесты (Surefire) и Testcontainers-тесты на реальном
   PostgreSQL 17 для каждой БД (Failsafe, `*IT`). Без локального JDK 21 выполняется в контейнере
   `eclipse-temurin:21` с доступом к Docker socket;
3. `frontend` — `npm ci`, `npm run typecheck`, `npm test`, `npm run build`;
4. `stack` — чистый `build`/`up` в **отдельном** Compose-проекте `rte-verify` (порты 13000/18080/18081,
   собственные volume), фактическая привязка портов (`docker compose port`), health всех сервисов и прокси frontend, серверная проверка ролей, изоляция БД
   (сеть, роли, таблицы), HTTP-smoke создания задания (`201` → повтор `200` → другой payload `409`,
   по одной строке task/idempotency/audit/outbox), доставка в эмулятор до `DELIVERY_ACCEPTED` с независимой
   проверкой `executionCount = 1` через API и SQL emulator-db, smoke потери ответа после исполнения (первая
   попытка `UNKNOWN`, повтор с новым `attemptId` и тем же `businessKey`, `ACKNOWLEDGED`, одно исполнение),
   `restart` и `down`/`up` без `-v` с проверкой маркерных записей, неизменной истории Flyway, повтора submit,
   внешних операций, попыток, числа исполнений и fault plan эмулятора; сценарии C05 на настоящих backend +
   emulator + двух PostgreSQL: `NORMAL` (подтверждение и отчёт), потеря ответа (одно подтверждение), `DUPLICATE`,
   `OLD_AFTER_NEW`, `MALFORMED` (receipt `4xx`, отправка `PARKED` без цикла), закрытие без результата с поздним
   `COMPLETED` и сверка (`MATCHED` и два расхождения). В конце проверочный стек удаляется
   вместе со своими volume; рабочий стек не затрагивается.

### Frontend и Playwright E2E (C06)

```bash
cd frontend
npm ci
npm run typecheck   # strict TypeScript: приложение, vite/playwright config, e2e
npm test            # Vitest + Testing Library (jsdom)
npm run build
npx playwright install chromium   # один раз: браузер для E2E
npm run e2e         # поднимает отдельный стек, прогоняет Playwright, удаляет стек
```

Unit/component-тесты проверяют видимое поведение и фактические запросы: полноту русских словарей всех enum, вход,
неверный пароль, выход и истечение `401` без сохранения учётных данных, разделение навигации ролей, двойной клик
(один POST), неизвестный исход (тот же ключ и payload) и новое намерение (новый ключ), то, что `DELIVERY_ACCEPTED` и
`CLOSED_WITHOUT_RESULT` не выглядят успехом, причину/предупреждение/конфликты действий оператора, loading/empty/error
и неизвестные коды. Регрессии G03 (`src/g03-regressions.test.tsx`, `operator.test.tsx`): безопасный начальный фокус диалога и два
Enter без POST, Tab/Shift+Tab/Escape; атомарная пагинация при задержке, ошибке, повторе и быстром переходе
(пересечение ID, подпись, строки); сброс маршрута при выходе и сохранение адреса при `401`; фокус на «Обновить»,
«Повторить» и после создания; отсутствие live-region у health и объявление только смены состояния
(MutationObserver); порядок «Кратко → Действия → журналы» и единый бейдж оператора. Каждая регрессия проверена
мутацией (возврат исходного поведения роняет тест).

`npm run e2e` (`frontend/e2e/run-e2e.mjs`) работает только со **своим** Compose-проектом `rte-e2e`: порты
`23000/28080/28081` на `127.0.0.1`, собственные volume; ждёт health с ограничением (`up --wait --wait-timeout`,
по умолчанию 600 с), при ошибке сохраняет логи Compose в `frontend/test-results/compose-logs.txt`, а в конце (и по
Ctrl+C) выполняет `down -v` только для `rte-e2e`. Рабочий стек `reliable-task-exchange` не затрагивается. Fault
plan эмулятора сбрасывается до и после каждого сценария; данные получают уникальный префикс прогона. Trace,
screenshot и video сохраняются только при падении (`frontend/test-results/`, HTML-отчёт — `frontend/playwright-report/`;
оба каталога в `.gitignore`); скриншоты проверки ширины экранов пишутся в `frontend/test-results/screenshots/`.
Против уже запущенного стенда: `E2E_BASE_URL=http://127.0.0.1:3000 npm run e2e:existing`.

Сценарии (`frontend/e2e/*.spec.ts`, Chromium, без mock API):

1. неверный вход → русская ошибка; инициатор и оператор видят только свою навигацию; учётные данные не в storage/URL;
   перезагрузка требует входа;
2. ответ на создание теряется в браузере после commit (обрыв ответа уже обработанного настоящим backend запроса —
   fault транспорта, а не подмена ответа) → «Результат отправки неизвестен» → повтор тем же ключом → в backend одно
   задание;
3. happy path через эмулятор: «В работе» и «Принято внешней системой…» до callback, «Выполнено» только после
   `COMPLETED`, запись в «Отчёте выполненных»;
4. `CONTENT_REJECTED` → инцидент у оператора → сброс fault и ручной повтор с причиной → попытка `MANUAL` в
   истории, «Выполнено», независимый `executionCount` эмулятора = 1;
5. закрытие без результата: у инициатора нет зелёного успеха и записи в отчёте; в журнале оператор и причина;
6. сверка → сохранённый «Совпадает» (или объяснимое расхождение) по-русски;
7. 390×844, 1280×800 и 1440×900: вход, списки, карточки, формы и диалог без горизонтальной прокрутки страницы, без
   разрыва обычных слов и без ошибок консоли/страницы; диалог открывается с фокусом на «Отмена», держит фокус,
   закрывается Escape и возвращает фокус;
8. регрессии G03 (`g03-regressions.spec.ts`): два Enter в диалоге закрытия → 0 POST и инцидент `OPEN` по API, явное
   подтверждение → 1 POST; пагинация с задержанным и оборванным ответом чтения; выход → оператор в своей очереди,
   «Назад»/reload без данных; фокус на «Обновить» во время запроса и на заголовке после создания; health без мутаций
   live-region за цикл опроса; 1280/1440 — нет разрыва обычных слов в карточке выполненного задания; 390 —
   координаты: действия выше попыток, журнала и сверок, форма повтора в пределах двух экранов.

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
| `RetryBackoffTest`, `NamespacedConfigurationTest` | backoff на ранних и огромных номерах, cap и jitter; только `RTE_LOG_FORMAT`/`RTE_DELIVERY_*`, worker выключен в приложении по умолчанию и включён в Compose, небезопасные настройки отвергаются |

Внешняя переменная `LOG_FORMAT` проекту безразлична: `scripts/verify.*` специально выставляют `LOG_FORMAT=json`
на весь прогон Maven и Compose.

Тесты эмулятора C04 (`emulator/src/test/java/...`) — реальный PostgreSQL и настоящий HTTP (JDK `HttpClient`):

| Тест | Что доказывает |
|---|---|
| `ExternalTaskIngressIT` | `202` и отдельное исполнение, result outbox, `executionCount = 1`; новый `attemptId` — новая попытка без исполнения; идемпотентный повтор и `409` конфликтов без перезаписи; `400`/`422` без `500` и с журналом; append-only в БД; пагинация диагностики |
| `IngressConcurrencyIT` | 16 одновременных разных `attemptId` одного `businessKey` → одна операция; 16 одинаковых → одна попытка; 4 конкурентных исполнителя → ровно одно исполнение на ключ; гонка новой операции под отклоняющим fault тратит его ровно один раз; конфликтующие `taskId` в гонке — один `503`, остальные `202`/`409`; конфликт, появившийся между проверкой и расходом fault, откатывает расход |
| `ConflictBeforeFaultIT` | для `UNAVAILABLE`/`TEMPORARY_ERROR`/`CONTENT_REJECTED` конфликты `businessKey` и `attemptId` получают `409`, план (режим, счётчик, версия) не меняется; следующий корректный запрос получает fault ровно один раз |
| `FaultModesIT` | control API (замена, сброс, CAS, валидация); каждый delivery-режим; последний fault тратится ровно одним из 10 параллельных запросов; потеря ответа после исполнения через TCP-таймаут и повтор с новым `attemptId` при одном исполнении |
| `ResultSenderIT` | все result-режимы против локального HTTP-приёмника, задержка по управляемым часам, план фиксируется при принятии, повторы и строгий порядок отправок; `400/404/409/422/302/410` → одна попытка и `PARKED`; `408/425/429/500/503`, зависание и обрыв → `PENDING` и повтор; `2xx` → `DELIVERED`; припаркованная отправка блокирует цепочку `DUPLICATE`/`OLD_AFTER_NEW`; устаревшая lease не паркует новую попытку; ограничения БД для `PARKED` |
| `ResultHttpClientTransportTest` | настоящий TCP-сервер: принятое соединение без заголовков → `RESPONSE_TIMEOUT` в пределах deadline и закрытое клиентом соединение; RST → `CONNECTION_FAILED`; отказ в соединении → `CONNECTION_FAILED`; цепочка причин (`CONNECT_TIMEOUT`); таблица классификации статусов |
| `LocalOnlyComposeBindingTest` | все три `ports` в `docker-compose.yml` привязаны к `${RTE_HOST_BIND_ADDRESS:-127.0.0.1}` |
| `EmulatorRestartIT` | принятая операция, попытки и fault plan переживают перезапуск; сбой посреди исполнения откатывается и не теряет операцию; `PARKED` не возвращается в очередь после перезапуска |
| `EmulatorSchemaUpgradeIT`, `EmulatorMigrationIT` | `V2` поверх `V1`, `V3` поверх `V2` с существующими result-данными, свежая схема `V1..V3`, `flyway validate`, только собственные таблицы |
| `IncomingTaskTest` | разбор и валидация контракта v1, отпечаток |

Тесты C05 (`backend/src/test/java/...`) — реальный PostgreSQL, callback сырыми байтами через настоящий HTTP,
diagnostics эмулятора — локальный HTTP-сервер:

| Тест | Что доказывает |
|---|---|
| `IncomingResultTest` | строгая валидация v1 и канонический отпечаток (пробелы, порядок полей, смещение, trim) |
| `ResultInboxIT` | callback без пользовательской аутентификации; malformed и oversized (2 MiB, прочитано 4097 байт) сохраняются; unknown `businessKey`/schema; replay `200` и conflict `409`; порядок получения против внешнего времени и обратного порядка commit; монотонное подтверждение; 16 одновременных дублей → одно сообщение и одно подтверждение; разные сообщения одного задания; append-only |
| `ResolutionIT` | закрытие без результата: очередь, отчёт, бизнес-статус, аудит, поздний `COMPLETED`; идемпотентность и переиспользование ключа (в том числе с ручным повтором); валидация и роли; 10 одновременных кликов; гонка с настоящим `COMPLETED`; переоткрытие новым поколением; отчёт — только свои подтверждённые, стабильная пагинация |
| `ReconciliationIT` | `MATCHED`, расхождения со стабильными кодами, несовпадение идентичности, 404, таймаут в пределах deadline, неразбираемый/слишком большой ответ, `500`; снимки неизменны, состояние не меняется; только оператор |
| `ResultSchemaUpgradeIT`, `BackendMigrationIT` | `V4` поверх реальной `V1..V3` с данными (запаркованная доставка → открытый инцидент), свежая `V1..V4`, `flyway validate`, новые ограничения |
| `ResultInvariantsIT` | C05R1: дубль с наибольшим `arrival_seq` становится текущим без повторного факта; обратный commit одного `messageId` не откатывает текущее и не искажает «самое раннее получение»; `COMPLETED` закрывает открытый инцидент один раз; закрытие и результат в обоих порядках; запаркованная доставка после подтверждения не открывает инцидент; согласованный снимок сверки под конкурентным изменением; невозможные счётчики diagnostics |
| `ResultRestartIT` | inbox, подтверждение, закрытие оператором и снимок сверки переживают перезапуск; повтор после рестарта — дубль |

Сквозной сценарий «настоящий backend C03 + настоящий эмулятор» (нормальная доставка и потеря ответа после
исполнения) проверяется Compose-smoke в `scripts/verify.*`: в одном Maven-модуле два приложения не запускаются,
потому что classpath backend (миграции, security) попал бы в контекст эмулятора.

Только backend: `mvnw.cmd -pl backend -am verify`; только эмулятор: `mvnw.cmd -pl emulator -am verify`.

Лог каждого запуска — `.verify/verify-<UTC>.log`, итог — `.verify/last-result.txt`.

Отдельные команды для разработки:

```bash
./mvnw test                  # быстрые тесты без Docker (нужен JDK 21)
./mvnw verify                # + Testcontainers (нужен Docker)
cd frontend && npm ci && npm run typecheck && npm test && npm run build
npm run dev                  # Vite dev server :5173, проксирует /backend и /emulator на :8080/:8081
```

## Нагрузка 5000 / 20 (C07)

```powershell
pwsh -File performance/run-perf.ps1
```

Отдельный Compose-проект `rte-perf` (127.0.0.1:24000/29080/29081, свои volumes), k6 в контейнере
`grafana/k6:1.3.0`: seed ровно 5000 различных заданий при 20 VU (профиль registry/ingress, worker выключен),
проверка реестра через API и read-only SQL, restart backend и повторная проверка 5000, drain через worker и эмулятор,
профиль чтения 20 VU по шести группам endpoint-ов. Результаты — `performance/results/<время>/` (не в Git), методика
и фактические числа — [docs/performance.md](docs/performance.md). Это измерения локального тестового стенда, не
production SLO.

## Миграции

- Flyway применяется автоматически при старте каждого сервиса, каждый — к своей БД и со своей
  `flyway_schema_history`.
- **Новая установка:** чистые volumes → backend применяет `V1…V6` по порядку, эмулятор — `V1…V3`; отдельных
  команд не нужно (`docker compose up -d --build --wait`).
- **Обновление существующих volumes:** `git pull` → `docker compose up -d --build --wait` (без `down -v`). При старте
  Flyway сверяет checksum уже применённых версий и применяет только недостающие, по возрастанию; при изменённой
  применённой миграции сервис не стартует (это защита, а не сбой). Резервная копия перед обновлением:
  `docker compose exec -T backend-db pg_dump -U backend backend > backend.sql` (аналогично для `emulator-db`).
  C07 новых миграций не добавляет.
- backend: `backend/src/main/resources/db/migration` (`V1__demo_users.sql`,
  `V2__tasks_idempotency_audit_outbox.sql`, `V3__delivery_worker_attempts.sql`,
  `V4__result_inbox_incidents_reconciliation.sql`, `V5__result_arrival_semantics.sql`,
  `V6__close_legacy_confirmed_incidents.sql`).
- Обновление существующей базы C05 (V4/V5) до V6: открытые инциденты заданий с уже подтверждённым исполнением,
  оставшиеся от V4, закрываются как `AUTO_CLOSED`/`EXECUTION_CONFIRMED` (`closed_at = greatest(opened_at,
  confirmed_at)`) с событием аудита `INCIDENT_AUTO_CLOSED` и признаком `migrationBackfill`; доставка, задание,
  факт результата и другие состояния инцидентов не меняются.
- emulator: `emulator/src/main/resources/db/migration` (`V1__emulator_settings.sql`,
  `V2__external_operations_faults_results.sql`, `V3__result_dispatch_parked.sql`).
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

## Известные ограничения

- Callback результатов не аутентифицирован (service-to-service во внутренней сети Compose); при
  `RTE_HOST_BIND_ADDRESS=0.0.0.0` его, как и control API эмулятора, может вызвать любой узел сети.
- Инцидент открывается только запаркованной доставкой; «результат не пришёл за N минут» как отдельная проблема и
  ручной повтор припаркованной отправки результата — не реализованы.
- Сверка — одно задание за запрос; массовая сверка и расписание — следующие этапы.
- Журнал receipt и снимки сверки растут без политики хранения (демо-стенд).
- Control и diagnostics API эмулятора — локальный демонстрационный механизм без аутентификации, не production API;
  поэтому порты стенда по умолчанию слушают только `127.0.0.1` (`RTE_HOST_BIND_ADDRESS`).
- Ручного повтора припаркованной (`PARKED`) отправки результата нет: такая отправка и следующие отправки той же
  операции остаются для диагностики.
- Потеря ответа моделируется удержанием запроса без ответа (до `RTE_EMULATOR_LOSE_RESPONSE_HOLD`), а не обрывом
  соединения с частичным телом.
- Журнал входящих запросов эмулятора растёт без ограничения срока хранения (демо-стенд).
- `Retry-After` внешнего сервиса не учитывается: задержку определяет собственный backoff.
- Владелец задания привязан к `demo_user`; реальная схема пользователей появится вместе со способом входа.
- Записи идемпотентности хранятся бессрочно (политика срока хранения ключей не определена).
- Списки используют offset-пагинацию: детерминирована при неизменных данных; при одновременных вставках
  новые задания сдвигают страницы (keyset-пагинация — при необходимости на этапе производительности).
- Аутентификация — демонстрационная HTTP Basic только для локального стенда: UI держит учётные данные в памяти
  вкладки (после перезагрузки — повторный вход); cookie/JWT-сессий, смены пароля и выхода «на сервере» нет.
- UI обновляет данные по кнопке «Обновить» (карточка инициатора — автоматически каждые 5 с, пока задание в
  работе); push-уведомлений нет.
- Отчёт выполненных и списки — offset-пагинация без фильтров и поиска.
- Эмулятор не защищён аутентификацией (внутренний стенд); БД эмулятора недоступна backend по сети и ролям.
- `npm run e2e` и `performance/run-perf.ps1` не входят в `scripts/verify.*` и запускаются отдельно.
- Нагрузочные числа — один прогон на одной локальной машине (Docker Desktop), не production SLO; профиль
  регистрации — registry/ingress (worker выключен), внешнее исполнение 5000 заданий измерялось отдельно как drain.
  Shell-варианта нагрузочного runner нет (проверен только PowerShell на Windows).
- Не проверялось: скринридеры (NVDA/JAWS/VoiceOver) — доступность проверена на уровне DOM/ARIA и фокуса;
  Firefox/WebKit (E2E только Chromium); реальный zoom 200% и масштабирование Windows; автоматический WCAG-скан
  (axe/Lighthouse); доступ из LAN; длительная (soak) нагрузка и отказоустойчивость под нагрузкой.
- Docker-образы собираются без запуска тестов; тесты — отдельный шаг `scripts/verify.*`.

## Требования

Публичная производная спецификация находится в [docs/requirements.md](docs/requirements.md),
решения — в [docs/decisions.md](docs/decisions.md), архитектура — в [docs/architecture.md](docs/architecture.md).
Спецификация написана для проекта заново и не содержит пользовательскую переписку.

## Конфиденциальность

Секреты, локальные данные, исходные сообщения пользователя и метаданные агентских сессий не должны
попадать в Git-репозиторий. Очищенный архив агентских сессий готовится и передаётся отдельно.
