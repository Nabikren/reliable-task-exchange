import { cancelBody, untilAborted } from './client';

/** Состояние сервиса с точки зрения UI. Коды внутренние; русские подписи — в компонентах. */
export type ServiceState = 'CHECKING' | 'UP' | 'DOWN' | 'UNREACHABLE';

export interface HealthResult {
  state: Exclude<ServiceState, 'CHECKING'>;
  checkedAt: string | null;
}

interface HealthPayload {
  status?: unknown;
  checkedAt?: unknown;
}

/** Deadline всего health-обмена: соединение, заголовки и полное чтение тела. */
export const HEALTH_TIMEOUT_MS = 5000;

const UNREACHABLE: HealthResult = { state: 'UNREACHABLE', checkedAt: null };

/**
 * Один health-запрос. Собственный deadline (зависшие заголовки или тело) → `UNREACHABLE`; внешняя отмена
 * (размонтирование) → исключение AbortError, чтобы вызывающий не планировал следующий опрос.
 */
export async function fetchHealth(
  baseUrl: string,
  signal?: AbortSignal,
  timeoutMs = HEALTH_TIMEOUT_MS,
): Promise<HealthResult> {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  const onExternalAbort = () => controller.abort();
  if (signal) {
    if (signal.aborted) controller.abort();
    else signal.addEventListener('abort', onExternalAbort, { once: true });
  }
  const externallyAborted = () => signal?.aborted === true;

  try {
    let response: Response;
    try {
      response = await untilAborted(
        fetch(`${baseUrl}/api/health`, { headers: { Accept: 'application/json' }, signal: controller.signal }),
        controller.signal,
      );
    } catch {
      if (externallyAborted()) throw new DOMException('Aborted', 'AbortError');
      return UNREACHABLE;
    }

    let text: string;
    try {
      text = await untilAborted(response.text(), controller.signal);
    } catch {
      cancelBody(response);
      if (externallyAborted()) throw new DOMException('Aborted', 'AbortError');
      return UNREACHABLE;
    }

    let payload: HealthPayload;
    try {
      payload = JSON.parse(text) as HealthPayload;
    } catch {
      // Ответ не JSON (например, страница ошибки прокси) — это не «работает».
      return { state: response.status >= 500 ? 'UNREACHABLE' : 'DOWN', checkedAt: null };
    }
    const checkedAt = typeof payload?.checkedAt === 'string' ? payload.checkedAt : null;
    if (response.ok && payload?.status === 'UP') return { state: 'UP', checkedAt };
    return { state: 'DOWN', checkedAt };
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', onExternalAbort);
  }
}
