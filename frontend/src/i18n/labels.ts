import type {
  API_ERROR_CODES,
  ATTEMPT_OUTCOMES,
  ATTEMPT_TRIGGERS,
  AUDIT_EVENT_TYPES,
  BUSINESS_STATUSES,
  DELIVERY_STATUSES,
  DISCREPANCY_CODES,
  INCIDENT_CLOSE_CODES,
  INCIDENT_OPEN_REASONS,
  INCIDENT_STATES,
  OUTBOX_STATUSES,
  RECEIPT_OUTCOMES,
  RECONCILIATION_ERRORS,
  RECONCILIATION_STATUSES,
  RESULT_STATUSES,
  ROLES,
} from '../api/types';

/**
 * Русские подписи машинных кодов. Каждый словарь типизирован как полный `Record` по списку кодов backend, поэтому
 * пропуск кода — ошибка компиляции. Неизвестный код (новая версия backend) показывается как
 * «Неизвестное состояние (CODE)» и не ломает страницу.
 */
type Dict<T extends readonly string[]> = Readonly<Record<T[number], string>>;

export const BUSINESS_STATUS_LABELS: Dict<typeof BUSINESS_STATUSES> = {
  IN_PROGRESS: 'В работе',
  ACTION_REQUIRED: 'Возникла проблема, её разбирает оператор',
  COMPLETED: 'Выполнено',
  CLOSED_WITHOUT_RESULT: 'Закрыто без подтверждённого результата',
};

/** Короткие подписи бизнес-статуса для таблиц оператора. */
export const BUSINESS_STATUS_SHORT: Dict<typeof BUSINESS_STATUSES> = {
  IN_PROGRESS: 'В работе',
  ACTION_REQUIRED: 'Нужен оператор',
  COMPLETED: 'Выполнено',
  CLOSED_WITHOUT_RESULT: 'Закрыто без результата',
};

export const DELIVERY_STATUS_LABELS: Dict<typeof DELIVERY_STATUSES> = {
  PENDING_DELIVERY: 'Ожидает передачи',
  DELIVERY_ACCEPTED: 'Принято внешней системой (не означает выполнение)',
  DELIVERY_PROBLEM: 'Проблема доставки',
};

/** Уточнение «В работе» для инициатора — без технических деталей. */
export const INITIATOR_PROGRESS_HINTS: Dict<typeof DELIVERY_STATUSES> = {
  PENDING_DELIVERY: 'Ожидает передачи во внешнюю систему',
  DELIVERY_ACCEPTED: 'Принято внешней системой, ожидается результат',
  DELIVERY_PROBLEM: 'Передача приостановлена, оператор разбирается',
};

export const OUTBOX_STATUS_LABELS: Dict<typeof OUTBOX_STATUSES> = {
  PENDING: 'Ожидает отправки',
  IN_PROGRESS: 'Отправляется',
  ACKNOWLEDGED: 'Приём подтверждён внешней системой',
  PARKED: 'Остановлена, нужен оператор',
};

export const ATTEMPT_OUTCOME_LABELS: Dict<typeof ATTEMPT_OUTCOMES> = {
  IN_PROGRESS: 'Выполняется',
  ACKNOWLEDGED: 'Приём подтверждён',
  RETRYABLE_ERROR: 'Временная ошибка, будет повтор',
  UNKNOWN: 'Исход неизвестен (ответ не получен)',
  PERMANENT_ERROR: 'Отказ внешней системы',
  PROTOCOL_ERROR: 'Нарушение протокола',
  ABANDONED_UNKNOWN: 'Прервана, исход неизвестен',
};

export const ATTEMPT_TRIGGER_LABELS: Dict<typeof ATTEMPT_TRIGGERS> = {
  AUTOMATIC: 'Автоматически',
  MANUAL: 'Ручной повтор',
};

export const RECONCILIATION_STATUS_LABELS: Dict<typeof RECONCILIATION_STATUSES> = {
  MATCHED: 'Совпадает',
  DISCREPANCIES_FOUND: 'Найдены расхождения',
  EXTERNAL_UNAVAILABLE: 'Ошибка сверки: внешняя система не ответила корректно',
};

export const RECONCILIATION_ERROR_LABELS: Dict<typeof RECONCILIATION_ERRORS> = {
  EXTERNAL_TIMEOUT: 'Внешняя система не ответила вовремя',
  EXTERNAL_RESPONSE_TOO_LARGE: 'Ответ внешней системы слишком большой',
  EXTERNAL_HTTP_ERROR: 'Внешняя система вернула ошибку HTTP',
  EXTERNAL_INTERRUPTED: 'Запрос сверки прерван',
  EXTERNAL_CONNECTION_FAILED: 'Нет соединения с внешней системой',
  EXTERNAL_RESPONSE_INVALID: 'Некорректный ответ внешней системы',
};

export const DISCREPANCY_LABELS: Dict<typeof DISCREPANCY_CODES> = {
  EXTERNAL_OPERATION_MISSING: 'Внешняя система не знает об этой операции',
  BUSINESS_KEY_MISMATCH: 'Не совпадает бизнес-ключ операции',
  TASK_ID_MISMATCH: 'Не совпадает идентификатор задания',
  ACKNOWLEDGED_ATTEMPT_MISSING_EXTERNALLY: 'Принятая по данным backend попытка отсутствует во внешней системе',
  EXTERNAL_ATTEMPT_UNKNOWN_TO_BACKEND: 'Внешняя система приняла попытку, неизвестную backend',
  EXECUTION_COUNT_ANOMALY: 'Операция исполнена во внешней системе более одного раза',
  CONFIRMED_WITHOUT_EXTERNAL_EXECUTION: 'Исполнение подтверждено, но внешняя система его не фиксирует',
  EXECUTED_BUT_NOT_CONFIRMED: 'Внешняя система исполнила операцию, подтверждение ещё не получено',
  RESULT_DISPATCH_PARKED: 'Отправка результата внешней системой остановлена',
  RESULT_DISPATCH_PENDING: 'Внешняя система ещё не доставила результат',
  ACCEPTED_EXTERNALLY_DELIVERY_NOT_ACKNOWLEDGED: 'Операция принята внешней системой, а доставка не подтверждена',
};

export const INCIDENT_STATE_LABELS: Dict<typeof INCIDENT_STATES> = {
  OPEN: 'Открыт',
  RESOLVED_WITHOUT_RESULT: 'Закрыт оператором без результата',
  AUTO_CLOSED: 'Закрыт автоматически',
};

export const INCIDENT_OPEN_REASON_LABELS: Dict<typeof INCIDENT_OPEN_REASONS> = {
  DELIVERY_PARKED: 'Доставка остановлена после отказа',
};

export const INCIDENT_CLOSE_CODE_LABELS: Dict<typeof INCIDENT_CLOSE_CODES> = {
  DELIVERY_ACCEPTED: 'внешняя система приняла доставку',
  EXECUTION_CONFIRMED: 'исполнение подтверждено',
  OPERATOR_RESOLVED: 'решение оператора',
};

export const RESULT_STATUS_LABELS: Dict<typeof RESULT_STATUSES> = {
  STARTED: 'Исполнение начато',
  COMPLETED: 'Исполнение завершено',
};

export const RECEIPT_OUTCOME_LABELS: Dict<typeof RECEIPT_OUTCOMES> = {
  ACCEPTED: 'Принято',
  DUPLICATE: 'Повтор',
  MESSAGE_ID_CONFLICT: 'Конфликт сообщения',
  MALFORMED_JSON: 'Неразбираемое тело',
  PAYLOAD_TOO_LARGE: 'Слишком большое тело',
  INVALID_FIELD: 'Некорректное поле',
  SCHEMA_VERSION_UNSUPPORTED: 'Неподдерживаемая версия',
  UNKNOWN_BUSINESS_KEY: 'Неизвестное задание',
};

export const AUDIT_EVENT_LABELS: Dict<typeof AUDIT_EVENT_TYPES> = {
  TASK_CREATED: 'Задание создано',
  DELIVERY_ATTEMPT_STARTED: 'Начата попытка доставки',
  DELIVERY_ACKNOWLEDGED: 'Внешняя система подтвердила приём',
  DELIVERY_RETRY_SCHEDULED: 'Запланирован автоматический повтор',
  DELIVERY_PARKED: 'Доставка остановлена',
  DELIVERY_LEASE_RECOVERED: 'Зависшая попытка восстановлена',
  MANUAL_RETRY_REQUESTED: 'Оператор запросил ручной повтор',
  RESULT_FIRST_ACCEPTED: 'Получен первый результат',
  RESULT_MESSAGE_ACCEPTED: 'Получен новый результат',
  EXECUTION_CONFIRMED: 'Исполнение подтверждено',
  RESULT_DUPLICATE_RECEIVED: 'Получен повтор результата',
  RESULT_CONFLICT_RECEIVED: 'Отклонён конфликтующий результат',
  INCIDENT_OPENED: 'Открыт инцидент',
  INCIDENT_REOPENED: 'Инцидент открыт повторно',
  INCIDENT_AUTO_CLOSED: 'Инцидент закрыт автоматически',
  INCIDENT_RESOLVED_WITHOUT_RESULT: 'Оператор закрыл инцидент без результата',
  RECONCILIATION_RUN: 'Выполнена сверка',
};

export const ROLE_LABELS: Dict<typeof ROLES> = {
  INITIATOR: 'Инициатор',
  OPERATOR: 'Оператор интеграции',
};

/** Понятные пользователю объяснения кодов ошибок API (поле `code` problem+json). */
export const API_ERROR_LABELS: Dict<typeof API_ERROR_CODES> = {
  VALIDATION_FAILED: 'Проверьте заполнение полей',
  MALFORMED_REQUEST: 'Сервер не смог разобрать запрос',
  UNSUPPORTED_MEDIA_TYPE: 'Неподдерживаемый формат запроса',
  METHOD_NOT_ALLOWED: 'Действие не поддерживается',
  NOT_FOUND: 'Не найдено',
  TASK_NOT_FOUND: 'Задание не найдено или недоступно',
  IDEMPOTENCY_KEY_REUSED: 'Ключ повтора уже использован для другого содержимого — начните новую отправку',
  OPERATOR_ACTION_KEY_REUSED: 'Ключ действия уже использован для другого действия — начните действие заново',
  DELIVERY_IN_PROGRESS: 'Доставка сейчас выполняется — дождитесь её исхода',
  DELIVERY_ALREADY_ACCEPTED: 'Внешняя система уже приняла доставку — повтор не нужен',
  EXECUTION_ALREADY_CONFIRMED: 'Исполнение уже подтверждено — закрывать без результата нельзя',
  NO_OPEN_INCIDENT: 'Открытого инцидента нет — возможно, он уже закрыт',
  RECONCILIATION_RUN_NOT_FOUND: 'Сверка не найдена',
  REQUEST_FAILED: 'Запрос не выполнен',
  INTERNAL_ERROR: 'Внутренняя ошибка сервера',
};

export const FIELD_VIOLATION_LABELS: Readonly<Record<string, string>> = {
  REQUIRED: 'Обязательное поле',
  BLANK: 'Поле не может быть пустым',
  TOO_LONG: 'Слишком длинное значение',
  INVALID_CHARACTERS: 'Недопустимые символы',
  OUT_OF_RANGE: 'Значение вне допустимого диапазона',
  INVALID_FORMAT: 'Неверный формат',
};

export function unknownLabel(code: string): string {
  return `Неизвестное состояние (${code})`;
}

/** Подпись кода; `null`/пусто → «—», неизвестный код → безопасная подпись с самим кодом. */
export function label(dict: Readonly<Record<string, string>>, code: string | null | undefined): string {
  if (code === null || code === undefined || code === '') return '—';
  return Object.prototype.hasOwnProperty.call(dict, code) ? (dict[code] as string) : unknownLabel(code);
}

export function knownCode(dict: Readonly<Record<string, string>>, code: string | null | undefined): boolean {
  return code != null && Object.prototype.hasOwnProperty.call(dict, code);
}
