import type { ApiClient, ApiResponse } from './client';
import type {
  AttemptHistory,
  AuditTrail,
  CompletedTask,
  CreateTaskResponse,
  CurrentUser,
  IncidentQueueItem,
  InitiatorTask,
  ManualRetryResponse,
  OperatorResult,
  OperatorTask,
  OperatorTaskDetail,
  PageView,
  Receipt,
  ReconciliationRun,
  ResolveResponse,
} from './types';

export interface TaskPayload {
  title: string;
  description: string;
}

export interface ReasonPayload {
  reason: string;
}

const page = (p: number, size: number) => `page=${p}&size=${size}`;
const id = (value: string) => encodeURIComponent(value);

/** Все вызовы backend, которые использует UI. Сигнал отмены передаётся для защиты от устаревших ответов. */
export function backendApi(client: ApiClient) {
  return {
    me: (authorization: string, signal?: AbortSignal) =>
      client.request<CurrentUser>('/api/me', { authorization, ...(signal ? { signal } : {}) }),

    initiator: {
      list: (p: number, size: number, signal?: AbortSignal) =>
        client.request<PageView<InitiatorTask>>(`/api/initiator/tasks?${page(p, size)}`, opt(signal)),
      get: (taskId: string, signal?: AbortSignal) =>
        client.request<InitiatorTask>(`/api/initiator/tasks/${id(taskId)}`, opt(signal)),
      create: (key: string, payload: TaskPayload): Promise<ApiResponse<CreateTaskResponse>> =>
        client.request<CreateTaskResponse>('/api/initiator/tasks', {
          method: 'POST',
          headers: { 'Idempotency-Key': key },
          body: payload,
        }),
      completed: (p: number, size: number, signal?: AbortSignal) =>
        client.request<PageView<CompletedTask>>(`/api/initiator/reports/completed?${page(p, size)}`, opt(signal)),
    },

    operator: {
      incidents: (p: number, size: number, signal?: AbortSignal) =>
        client.request<PageView<IncidentQueueItem>>(`/api/operator/incidents?${page(p, size)}`, opt(signal)),
      tasks: (p: number, size: number, signal?: AbortSignal) =>
        client.request<PageView<OperatorTask>>(`/api/operator/tasks?${page(p, size)}`, opt(signal)),
      task: (taskId: string, signal?: AbortSignal) =>
        client.request<OperatorTaskDetail>(`/api/operator/tasks/${id(taskId)}`, opt(signal)),
      result: (taskId: string, signal?: AbortSignal) =>
        client.request<OperatorResult>(`/api/operator/tasks/${id(taskId)}/result`, opt(signal)),
      attempts: (taskId: string, signal?: AbortSignal) =>
        client.request<AttemptHistory>(`/api/operator/tasks/${id(taskId)}/attempts`, opt(signal)),
      audit: (taskId: string, signal?: AbortSignal) =>
        client.request<AuditTrail>(`/api/operator/tasks/${id(taskId)}/audit`, opt(signal)),
      reconciliations: (taskId: string, signal?: AbortSignal) =>
        client.request<ReconciliationRun[]>(`/api/operator/tasks/${id(taskId)}/reconciliations`, opt(signal)),
      receipts: (p: number, size: number, signal?: AbortSignal) =>
        client.request<PageView<Receipt>>(`/api/operator/result-receipts?${page(p, size)}`, opt(signal)),
      retry: (taskId: string, key: string, payload: ReasonPayload) =>
        client.request<ManualRetryResponse>(`/api/operator/tasks/${id(taskId)}/retry`, {
          method: 'POST',
          headers: { 'Idempotency-Key': key },
          body: payload,
        }),
      resolve: (taskId: string, key: string, payload: ReasonPayload) =>
        client.request<ResolveResponse>(`/api/operator/tasks/${id(taskId)}/resolve-without-result`, {
          method: 'POST',
          headers: { 'Idempotency-Key': key },
          body: payload,
        }),
      reconcile: (taskId: string) =>
        client.request<ReconciliationRun>(`/api/operator/tasks/${id(taskId)}/reconciliations`, {
          method: 'POST',
          timeoutMs: 30000,
        }),
    },
  };
}

function opt(signal?: AbortSignal) {
  return signal ? { signal } : {};
}

export type BackendApi = ReturnType<typeof backendApi>;
