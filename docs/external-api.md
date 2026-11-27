# Контракт внешнего сервиса v1

Узкий HTTP-контракт, по которому backend доставляет задания во внешнюю систему. Эмулятор (C04) реализует его
без изменений; backend (C03) проверен и против настоящего локального HTTP-сервера, и против эмулятора в Compose.
Ответ о результате исполнения приходит отдельным callback — см. [result-api.md](result-api.md).

## Запрос

```http
POST /api/external/tasks
Content-Type: application/json
Accept: application/json
```

```json
{
  "schemaVersion": 1,
  "taskId": "8f3a…",
  "businessKey": "c41e…",
  "attemptId": "0b7d…",
  "title": "Сверить остатки",
  "description": "Склад №3"
}
```

| Поле | Смысл |
|---|---|
| `schemaVersion` | версия схемы сообщения, сейчас `1` |
| `taskId` | внутреннее задание backend (информативно) |
| `businessKey` | **ключ единственного исполнения**: одинаков на всех попытках одного задания; внешний сервис обязан исполнять операцию не более одного раза на `businessKey` |
| `attemptId` | новый UUID каждой фактической HTTP-отправки (автоматический или ручной повтор никогда не переиспользует прежний) |
| `title`, `description` | нормализованное содержимое задания (≤ 200 / ≤ 4000 символов) |

Аутентификации нет (внутренняя сеть стенда). Учётные данные пользователей backend никогда не передаются.
Таймауты на стороне backend: соединение `RTE_DELIVERY_CONNECT_TIMEOUT` (2 с), ответ
`RTE_DELIVERY_REQUEST_TIMEOUT` (10 с). Весь обмен — соединение, заголовки **и полное тело ответа** —
ограничен общим deadline `connect + request`; если тело `202` не завершилось к этому моменту, обмен
отменяется (соединение закрывается) с исходом `UNKNOWN`/`RESPONSE_BODY_TIMEOUT`. Тело неуспешных статусов
не читается.

## Успешный ответ — только `202 Accepted`

```http
HTTP/1.1 202 Accepted
Content-Type: application/json
```

```json
{"accepted": true, "businessKey": "c41e…", "attemptId": "0b7d…"}
```

Доставка считается подтверждённой, только если одновременно: статус `202`, тело — JSON не длиннее 8 КиБ,
`accepted = true`, `businessKey` и `attemptId` совпадают с отправленными. Повторная попытка с тем же
`businessKey` (после потерянного ответа) должна получать `202` с **текущим** `attemptId` без повторного
исполнения.

`202` означает приём, а не исполнение: результат работы приходит отдельным асинхронным сообщением
([result-api.md](result-api.md)). Задание с подтверждённым приёмом имеет статус `DELIVERY_ACCEPTED` и не попадает в отчёт о выполнении.

## Классификация ответов backend

| Исход | Условие | Действие backend |
|---|---|---|
| `ACKNOWLEDGED` | корректный `202` (см. выше) | outbox `ACKNOWLEDGED`, задание `DELIVERY_ACCEPTED`; больше не отправляется |
| `RETRYABLE_ERROR` | отказ/таймаут соединения (запрос не ушёл), `408`, `425`, `429`, `5xx` | повтор с capped exponential backoff и jitter, без лимита числа попыток |
| `UNKNOWN` | таймаут ответа, обрыв/reset после отправки, тело `202` оборвалось (`RESPONSE_BODY_LOST`) или не завершилось к deadline (`RESPONSE_BODY_TIMEOUT`) | сервис мог исполнить операцию — повтор с новым `attemptId` и тем же `businessKey` |
| `PERMANENT_ERROR` | `400`, `409`, `422` | parking: outbox `PARKED`, задание `DELIVERY_PROBLEM`; только ручной повтор |
| `PROTOCOL_ERROR` | `202` с пустым, неразбираемым, слишком большим телом, `accepted ≠ true`, чужие `businessKey`/`attemptId`; любой другой статус (`200`, `201`, `204`, `3xx`, `401`, `403`, `404`, …) | parking, как содержательный отказ |

Почему протокольная ошибка паркуется, а не повторяется: нарушение контракта (неверный адрес, чужой
сервис, ошибка версии) не исправится само, а бесконечные повторы скрыли бы проблему. Повторная отправка
при этом безопасна благодаря `businessKey`, поэтому оператор может запросить ручной повтор после исправления.
Ложным успехом такой ответ не становится никогда.

Тело ответа внешнего сервиса не сохраняется: в попытку и аудит записываются только HTTP-статус и
машинный код исхода (`HTTP_503`, `CONNECT_FAILED`, `RESPONSE_TIMEOUT`, `MALFORMED_SUCCESS_BODY`, …).

## Уточнения поведения эмулятора (C04, совместимые)

Эмулятор не добавляет к контракту новых обязательных полей и служебных заголовков. Он уточняет семантику
ответов, которую backend уже классифицирует:

| Ситуация | Ответ эмулятора | Классификация backend |
|---|---|---|
| новый `businessKey` | `202`, операция принята (исполнение — отдельно) | `ACKNOWLEDGED` |
| новый `attemptId` известного `businessKey` с теми же `taskId` и данными | `202` с **текущим** `attemptId`; попытка сохранена, второго исполнения нет | `ACKNOWLEDGED` |
| повтор того же `attemptId` с тем же содержимым | идемпотентный `202`, новых строк нет | `ACKNOWLEDGED` |
| тот же `attemptId` с другим содержимым; тот же `businessKey` с другим `taskId`/данными | `409` (`ATTEMPT_ID_CONFLICT` / `BUSINESS_KEY_CONFLICT`) | `PERMANENT_ERROR` |
| неразбираемое тело, невалидные UUID/поля | `400` (`MALFORMED_REQUEST` / `INVALID_FIELD`) | `PERMANENT_ERROR` |
| неизвестная `schemaVersion` | `422` (`SCHEMA_VERSION_UNSUPPORTED`) | `PERMANENT_ERROR` |
| fault `UNAVAILABLE` / `TEMPORARY_ERROR` | `503` до принятия | `RETRYABLE_ERROR` |
| fault `CONTENT_REJECTED` | `422` до принятия | `PERMANENT_ERROR` |
| fault `LOSE_RESPONSE_AFTER_EXECUTION` | операция принята и **исполнена**, ответ не отправляется (запрос удерживается) | `UNKNOWN` → повтор с новым `attemptId` → `202` |

Приоритет (C04R1): невалидный запрос (`400`/`422`) и конфликт идентичности (`409`) определяются **до**
применения delivery-fault и не расходуют его; fault-режим действует только на валидный непротиворечивый
запрос — новый или повтор.

Тела ошибок — `application/problem+json` с полем `code`; backend их не читает. Число HTTP-запросов не равно
числу исполнений: независимый счётчик — `GET /api/diagnostics/operations/{businessKey}/execution-count`.

## API инициатора и оператора backend (C05)

Подтверждение доставки ≠ исполнение; операторское закрытие ≠ исполнение. Технические детали lease и ошибок
доставки инициатору не показываются; сырое тело callback не показывается никому.

| Метод и путь | Роль | Назначение |
|---|---|---|
| `GET /api/initiator/tasks`, `GET /api/initiator/tasks/{taskId}` | INITIATOR | свои задания: `status` (доставка), `businessStatus` (`IN_PROGRESS`/`ACTION_REQUIRED`/`COMPLETED`/`CLOSED_WITHOUT_RESULT`), `executionConfirmed`, `confirmedAt`, `resultSummary`; чужое → `404` |
| `GET /api/initiator/reports/completed?page=&size=` | INITIATOR | отчёт выполненных: только свои задания с подтверждённым внешним `COMPLETED`, `confirmedAt desc, taskId desc` |
| `POST /api/external/results` | — (service-to-service) | callback результатов, см. [result-api.md](result-api.md) |
| `GET /api/operator/tasks/{taskId}/result` | OPERATOR | доставка, текущее принятое сообщение, подтверждённое исполнение, последний receipt, история receipt (без тела), логические сообщения, инциденты |
| `GET /api/operator/result-receipts?page=&size=` | OPERATOR | все вызовы callback, в том числе неразбираемые и с неизвестным `businessKey` |
| `GET /api/operator/incidents?page=&size=` | OPERATOR | очередь внимания: открытые инциденты |
| `POST /api/operator/tasks/{taskId}/resolve-without-result` + `Idempotency-Key`, `{"reason": "..."}` | OPERATOR | закрыть инцидент без внешнего результата; `200`, повтор — `200` + `Idempotent-Replayed: true`; другой запрос с тем же ключом — `409 OPERATOR_ACTION_KEY_REUSED`; нет открытого инцидента — `409 NO_OPEN_INCIDENT`; исполнение уже подтверждено — `409 EXECUTION_ALREADY_CONFIRMED` |
| `POST /api/operator/tasks/{taskId}/reconciliations` | OPERATOR | сверка одного задания с внешним сервисом через его diagnostics API; `201` + неизменяемый снимок |
| `GET /api/operator/reconciliations/{runId}`, `GET /api/operator/tasks/{taskId}/reconciliations` | OPERATOR | чтение снимков сверки |
