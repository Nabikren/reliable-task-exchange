import { useEffect, useState } from 'react';
import { fetchHealth, type ServiceState } from './api/health';

export interface ServiceHealth {
  state: ServiceState;
  checkedAt: string | null;
}

export function useServiceHealth(baseUrl: string, intervalMs = 15000): ServiceHealth {
  const [health, setHealth] = useState<ServiceHealth>({ state: 'CHECKING', checkedAt: null });

  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;

    const poll = async () => {
      try {
        const result = await fetchHealth(baseUrl, controller.signal);
        setHealth(result);
      } catch {
        return; // запрос отменён при размонтировании
      }
      timer = setTimeout(() => void poll(), intervalMs);
    };
    void poll();

    return () => {
      controller.abort();
      if (timer !== undefined) clearTimeout(timer);
    };
  }, [baseUrl, intervalMs]);

  return health;
}
