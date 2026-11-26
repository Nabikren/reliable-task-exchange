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

export async function fetchHealth(baseUrl: string, signal?: AbortSignal): Promise<HealthResult> {
  let response: Response;
  try {
    response = await fetch(`${baseUrl}/api/health`, {
      headers: { Accept: 'application/json' },
      ...(signal ? { signal } : {}),
    });
  } catch (error) {
    if (error instanceof DOMException && error.name === 'AbortError') {
      throw error;
    }
    return { state: 'UNREACHABLE', checkedAt: null };
  }

  let payload: HealthPayload = {};
  try {
    payload = (await response.json()) as HealthPayload;
  } catch {
    // Ответ не JSON (например, страница ошибки прокси) — это не «работает».
    return { state: response.status >= 500 ? 'UNREACHABLE' : 'DOWN', checkedAt: null };
  }

  const checkedAt = typeof payload.checkedAt === 'string' ? payload.checkedAt : null;
  if (response.ok && payload.status === 'UP') {
    return { state: 'UP', checkedAt };
  }
  return { state: 'DOWN', checkedAt };
}
