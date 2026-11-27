import { useEffect, useState } from 'react';
import { HEALTH_TIMEOUT_MS, fetchHealth, type ServiceState } from './api/health';

export interface ServiceHealth {
  state: ServiceState;
  checkedAt: string | null;
}

/**
 * Опрос health без перекрытий: следующий запрос планируется только после завершения предыдущего (каждый ограничен
 * собственным deadline). Размонтирование отменяет текущий запрос и не планирует новый.
 */
export function useServiceHealth(baseUrl: string, intervalMs = 15000, timeoutMs = HEALTH_TIMEOUT_MS): ServiceHealth {
  const [health, setHealth] = useState<ServiceHealth>({ state: 'CHECKING', checkedAt: null });

  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;

    const poll = async () => {
      try {
        const result = await fetchHealth(baseUrl, controller.signal, timeoutMs);
        if (controller.signal.aborted) return;
        setHealth(result);
      } catch {
        return; // запрос отменён при размонтировании
      }
      if (!controller.signal.aborted) timer = setTimeout(() => void poll(), intervalMs);
    };
    void poll();

    return () => {
      controller.abort();
      if (timer !== undefined) clearTimeout(timer);
    };
  }, [baseUrl, intervalMs, timeoutMs]);

  return health;
}
