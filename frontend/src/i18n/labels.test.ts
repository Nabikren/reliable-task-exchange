import {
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
import {
  API_ERROR_LABELS,
  ATTEMPT_OUTCOME_LABELS,
  ATTEMPT_TRIGGER_LABELS,
  AUDIT_EVENT_LABELS,
  BUSINESS_STATUS_LABELS,
  BUSINESS_STATUS_SHORT,
  DELIVERY_STATUS_LABELS,
  DISCREPANCY_LABELS,
  INCIDENT_CLOSE_CODE_LABELS,
  INCIDENT_OPEN_REASON_LABELS,
  INCIDENT_STATE_LABELS,
  INITIATOR_PROGRESS_HINTS,
  OUTBOX_STATUS_LABELS,
  RECEIPT_OUTCOME_LABELS,
  RECONCILIATION_ERROR_LABELS,
  RECONCILIATION_STATUS_LABELS,
  RESULT_STATUS_LABELS,
  ROLE_LABELS,
  label,
} from './labels';

const CASES: Array<[string, readonly string[], Readonly<Record<string, string>>]> = [
  ['бизнес-статус', BUSINESS_STATUSES, BUSINESS_STATUS_LABELS],
  ['бизнес-статус (кратко)', BUSINESS_STATUSES, BUSINESS_STATUS_SHORT],
  ['доставка', DELIVERY_STATUSES, DELIVERY_STATUS_LABELS],
  ['подсказка инициатору', DELIVERY_STATUSES, INITIATOR_PROGRESS_HINTS],
  ['outbox', OUTBOX_STATUSES, OUTBOX_STATUS_LABELS],
  ['исход попытки', ATTEMPT_OUTCOMES, ATTEMPT_OUTCOME_LABELS],
  ['триггер попытки', ATTEMPT_TRIGGERS, ATTEMPT_TRIGGER_LABELS],
  ['статус сверки', RECONCILIATION_STATUSES, RECONCILIATION_STATUS_LABELS],
  ['ошибка сверки', RECONCILIATION_ERRORS, RECONCILIATION_ERROR_LABELS],
  ['расхождение', DISCREPANCY_CODES, DISCREPANCY_LABELS],
  ['состояние инцидента', INCIDENT_STATES, INCIDENT_STATE_LABELS],
  ['причина инцидента', INCIDENT_OPEN_REASONS, INCIDENT_OPEN_REASON_LABELS],
  ['закрытие инцидента', INCIDENT_CLOSE_CODES, INCIDENT_CLOSE_CODE_LABELS],
  ['статус результата', RESULT_STATUSES, RESULT_STATUS_LABELS],
  ['исход callback', RECEIPT_OUTCOMES, RECEIPT_OUTCOME_LABELS],
  ['событие аудита', AUDIT_EVENT_TYPES, AUDIT_EVENT_LABELS],
  ['код ошибки API', API_ERROR_CODES, API_ERROR_LABELS],
  ['роль', ROLES, ROLE_LABELS],
];

describe('русские отображения машинных кодов', () => {
  it.each(CASES)('%s: каждый код backend имеет русскую подпись и лишних ключей нет', (_name, codes, dict) => {
    expect(Object.keys(dict).sort()).toEqual([...codes].sort());
    for (const code of codes) {
      const text = label(dict, code);
      expect(text).toMatch(/[А-Яа-яЁё]/);
      expect(text).not.toContain(code);
    }
  });

  it('неизвестный код показывается безопасно, пустой — прочерком', () => {
    expect(label(BUSINESS_STATUS_LABELS, 'SOMETHING_NEW')).toBe('Неизвестное состояние (SOMETHING_NEW)');
    expect(label(BUSINESS_STATUS_LABELS, 'toString')).toBe('Неизвестное состояние (toString)');
    expect(label(BUSINESS_STATUS_LABELS, null)).toBe('—');
  });

  it('приём внешней системой не называется выполнением', () => {
    expect(DELIVERY_STATUS_LABELS.DELIVERY_ACCEPTED).not.toMatch(/^Выполнено/);
    expect(OUTBOX_STATUS_LABELS.ACKNOWLEDGED).not.toMatch(/Выполнено/);
    expect(BUSINESS_STATUS_LABELS.CLOSED_WITHOUT_RESULT).not.toMatch(/Выполнено/);
    expect(BUSINESS_STATUS_LABELS.COMPLETED).toBe('Выполнено');
  });
});
