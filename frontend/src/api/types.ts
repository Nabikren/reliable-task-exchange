/**
 * Типы публичного API backend (C02–C05). Значения enum — машинные коды backend; русские подписи живут в
 * `i18n/labels.ts`. Поля, которых нет в DTO, сюда не добавляются.
 */

export const BUSINESS_STATUSES = ['IN_PROGRESS', 'ACTION_REQUIRED', 'COMPLETED', 'CLOSED_WITHOUT_RESULT'] as const;
export type BusinessStatus = (typeof BUSINESS_STATUSES)[number];

export const DELIVERY_STATUSES = ['PENDING_DELIVERY', 'DELIVERY_ACCEPTED', 'DELIVERY_PROBLEM'] as const;
export type DeliveryStatus = (typeof DELIVERY_STATUSES)[number];

export const OUTBOX_STATUSES = ['PENDING', 'IN_PROGRESS', 'ACKNOWLEDGED', 'PARKED'] as const;
export type OutboxStatus = (typeof OUTBOX_STATUSES)[number];

export const ATTEMPT_OUTCOMES = [
  'IN_PROGRESS',
  'ACKNOWLEDGED',
  'RETRYABLE_ERROR',
  'UNKNOWN',
  'PERMANENT_ERROR',
  'PROTOCOL_ERROR',
  'ABANDONED_UNKNOWN',
] as const;
export type AttemptOutcome = (typeof ATTEMPT_OUTCOMES)[number];

export const ATTEMPT_TRIGGERS = ['AUTOMATIC', 'MANUAL'] as const;
export type AttemptTrigger = (typeof ATTEMPT_TRIGGERS)[number];

export const RECONCILIATION_STATUSES = ['MATCHED', 'DISCREPANCIES_FOUND', 'EXTERNAL_UNAVAILABLE'] as const;
export type ReconciliationStatus = (typeof RECONCILIATION_STATUSES)[number];

export const RECONCILIATION_ERRORS = [
  'EXTERNAL_TIMEOUT',
  'EXTERNAL_RESPONSE_TOO_LARGE',
  'EXTERNAL_HTTP_ERROR',
  'EXTERNAL_INTERRUPTED',
  'EXTERNAL_CONNECTION_FAILED',
  'EXTERNAL_RESPONSE_INVALID',
] as const;

export const DISCREPANCY_CODES = [
  'EXTERNAL_OPERATION_MISSING',
  'BUSINESS_KEY_MISMATCH',
  'TASK_ID_MISMATCH',
  'ACKNOWLEDGED_ATTEMPT_MISSING_EXTERNALLY',
  'EXTERNAL_ATTEMPT_UNKNOWN_TO_BACKEND',
  'EXECUTION_COUNT_ANOMALY',
  'CONFIRMED_WITHOUT_EXTERNAL_EXECUTION',
  'EXECUTED_BUT_NOT_CONFIRMED',
  'RESULT_DISPATCH_PARKED',
  'RESULT_DISPATCH_PENDING',
  'ACCEPTED_EXTERNALLY_DELIVERY_NOT_ACKNOWLEDGED',
] as const;

export const INCIDENT_STATES = ['OPEN', 'RESOLVED_WITHOUT_RESULT', 'AUTO_CLOSED'] as const;
export const INCIDENT_OPEN_REASONS = ['DELIVERY_PARKED'] as const;
export const INCIDENT_CLOSE_CODES = ['DELIVERY_ACCEPTED', 'EXECUTION_CONFIRMED', 'OPERATOR_RESOLVED'] as const;

export const RESULT_STATUSES = ['STARTED', 'COMPLETED'] as const;

export const RECEIPT_OUTCOMES = [
  'ACCEPTED',
  'DUPLICATE',
  'MESSAGE_ID_CONFLICT',
  'MALFORMED_JSON',
  'PAYLOAD_TOO_LARGE',
  'INVALID_FIELD',
  'SCHEMA_VERSION_UNSUPPORTED',
  'UNKNOWN_BUSINESS_KEY',
] as const;

export const AUDIT_EVENT_TYPES = [
  'TASK_CREATED',
  'DELIVERY_ATTEMPT_STARTED',
  'DELIVERY_ACKNOWLEDGED',
  'DELIVERY_RETRY_SCHEDULED',
  'DELIVERY_PARKED',
  'DELIVERY_LEASE_RECOVERED',
  'MANUAL_RETRY_REQUESTED',
  'RESULT_FIRST_ACCEPTED',
  'RESULT_MESSAGE_ACCEPTED',
  'EXECUTION_CONFIRMED',
  'RESULT_DUPLICATE_RECEIVED',
  'RESULT_CONFLICT_RECEIVED',
  'INCIDENT_OPENED',
  'INCIDENT_REOPENED',
  'INCIDENT_AUTO_CLOSED',
  'INCIDENT_RESOLVED_WITHOUT_RESULT',
  'RECONCILIATION_RUN',
] as const;

export const API_ERROR_CODES = [
  'VALIDATION_FAILED',
  'MALFORMED_REQUEST',
  'UNSUPPORTED_MEDIA_TYPE',
  'METHOD_NOT_ALLOWED',
  'NOT_FOUND',
  'TASK_NOT_FOUND',
  'IDEMPOTENCY_KEY_REUSED',
  'OPERATOR_ACTION_KEY_REUSED',
  'DELIVERY_IN_PROGRESS',
  'DELIVERY_ALREADY_ACCEPTED',
  'EXECUTION_ALREADY_CONFIRMED',
  'NO_OPEN_INCIDENT',
  'RECONCILIATION_RUN_NOT_FOUND',
  'REQUEST_FAILED',
  'INTERNAL_ERROR',
] as const;

export const ROLES = ['INITIATOR', 'OPERATOR'] as const;
export type Role = (typeof ROLES)[number];

/** Неизвестный backend-код допустим: UI показывает его безопасно, а не падает. */
type Code<T extends string> = T | (string & {});

export interface CurrentUser {
  username: string;
  roles: string[];
}

export interface PageView<T> {
  items: T[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export interface InitiatorTask {
  taskId: string;
  title: string;
  description: string;
  status: Code<DeliveryStatus>;
  businessStatus: Code<BusinessStatus>;
  executionConfirmed: boolean;
  confirmedAt: string | null;
  resultSummary: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface CreateTaskResponse {
  replayed: boolean;
  task: InitiatorTask;
}

export interface CompletedTask {
  taskId: string;
  title: string;
  confirmedAt: string;
  resultSummary: string | null;
  createdAt: string;
}

export interface OperatorTask {
  taskId: string;
  businessKey: string;
  initiator: { id: number; username: string };
  title: string;
  description: string;
  status: Code<DeliveryStatus>;
  businessStatus: Code<BusinessStatus>;
  executionConfirmed: boolean;
  confirmedAt: string | null;
  latestIncidentState: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface Delivery {
  outboxId: number;
  messageType: string;
  schemaVersion: number;
  status: Code<OutboxStatus>;
  availableAt: string;
  attemptCount: number;
  lockedUntil: string | null;
  lastErrorCode: string | null;
  lastErrorDetail: string | null;
  acknowledgedAt: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface OperatorTaskDetail {
  task: OperatorTask;
  delivery: Delivery | null;
}

export interface AuditEvent {
  eventId: number;
  eventType: string;
  actor: { userId: number | null; username: string | null; role: string | null };
  occurredAt: string;
  details: Record<string, unknown> | null;
}

export interface AuditTrail {
  taskId: string;
  events: AuditEvent[];
}

export interface Attempt {
  attemptId: string;
  attemptNumber: number;
  trigger: Code<AttemptTrigger>;
  outcome: Code<AttemptOutcome>;
  workerId: string | null;
  startedAt: string;
  finishedAt: string | null;
  httpStatus: number | null;
  errorCode: string | null;
  errorDetail: string | null;
}

export interface AttemptHistory {
  taskId: string;
  businessKey: string;
  attempts: Attempt[];
}

export interface Receipt {
  arrivalSeq: number;
  receivedAt: string;
  outcome: string;
  httpStatus: number;
  errorField: string | null;
  observedBytes: number;
  bodyTruncated: boolean;
  declaredLength: number | null;
  bodySha256: string;
  messageId: string | null;
  businessKey: string | null;
  taskId: string | null;
  resultStatus: string | null;
  externalCreatedAt: string | null;
}

export interface ResultMessage {
  messageId: string;
  resultStatus: string;
  externalCreatedAt: string;
  details: string | null;
  earliestArrivalSeq: number;
  createdByArrivalSeq: number;
  acceptedAt: string;
}

export interface Incident {
  incidentId: number;
  generation: number;
  state: string;
  openReason: string;
  openedAt: string;
  closedAt: string | null;
  closedBy: string | null;
  closeReason: string | null;
  closeCode: string | null;
}

export interface OperatorResult {
  taskId: string;
  businessKey: string;
  businessStatus: Code<BusinessStatus>;
  deliveryStatus: Code<DeliveryStatus>;
  confirmedCompletion: { confirmed: boolean; messageId: string | null; arrivalSeq: number | null; confirmedAt: string | null };
  currentResult: {
    messageId: string;
    resultStatus: string;
    externalCreatedAt: string;
    details: string | null;
    arrivalSeq: number;
  } | null;
  latestReceipt: Receipt | null;
  receipts: Receipt[];
  messages: ResultMessage[];
  incidents: Incident[];
}

export interface IncidentQueueItem {
  incidentId: number;
  taskId: string;
  businessKey: string;
  title: string;
  generation: number;
  openReason: string;
  openedAt: string;
  deliveryStatus: string | null;
}

export interface ManualRetryResponse {
  replayed: boolean;
  taskId: string;
  previousStatus: string;
  scheduledStatus: string;
  scheduledAt: string;
}

export interface ResolveResponse {
  replayed: boolean;
  taskId: string;
  incidentId: number;
  generation: number;
  previousState: string;
  newState: string;
  resolvedAt: string;
  executionConfirmed: boolean;
}

export interface Discrepancy {
  code: string;
  detail?: string;
  [key: string]: unknown;
}

export interface ReconciliationRun {
  runId: string;
  taskId: string;
  businessKey: string;
  operator: string | null;
  startedAt: string;
  finishedAt: string | null;
  status: Code<ReconciliationStatus>;
  errorCode: string | null;
  externalHttpStatus: number | null;
  discrepancies: Discrepancy[] | null;
  localSnapshot: Record<string, unknown> | null;
  externalSnapshot: Record<string, unknown> | null;
}
