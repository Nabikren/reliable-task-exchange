import { useEffect, useRef, useState } from 'react';
import type { ServiceState } from '../api/health';

const LABELS: Record<ServiceState, string> = {
  CHECKING: 'Проверка…',
  UP: 'Работает',
  DOWN: 'Неисправен',
  UNREACHABLE: 'Нет связи',
};

export interface HealthIndicatorProps {
  title: string;
  state: ServiceState;
  checkedAt: string | null;
}

/**
 * Объявление только при смене состояния сервиса (не при каждом опросе): первая проверка «работает» не объявляется,
 * переход в «неисправен/нет связи» и восстановление объявляются один раз.
 */
export function healthAnnouncement(title: string, previous: ServiceState, next: ServiceState): string | null {
  if (previous === next || next === 'CHECKING') return null;
  if (next === 'UP') return previous === 'CHECKING' ? null : `${title}: снова работает.`;
  return `${title}: ${LABELS[next].toLowerCase()}.`;
}

/**
 * Постоянный индикатор — обычный текст (без role=status/aria-live), поэтому обновление времени проверки каждые
 * 15 с не попадает в речевой поток. Изменение состояния объявляет отдельный live-region.
 */
export function HealthIndicator({ title, state, checkedAt }: HealthIndicatorProps) {
  const time = checkedAt ? new Date(checkedAt).toLocaleTimeString('ru-RU') : null;
  const previous = useRef<ServiceState>(state);
  const [announcement, setAnnouncement] = useState('');

  useEffect(() => {
    const text = healthAnnouncement(title, previous.current, state);
    if (state !== 'CHECKING') previous.current = state;
    if (text) setAnnouncement(text);
  }, [title, state]);

  return (
    <div className={`health health--${state.toLowerCase()}`} data-health-state={state}>
      <span className="health__dot" aria-hidden="true" />
      <span className="health__title">{title}</span>
      <span className="health__state">{LABELS[state]}</span>
      {time && <span className="health__time">проверено в {time}</span>}
      <span className="visually-hidden" role="status" aria-live="polite" aria-atomic="true">
        {announcement}
      </span>
    </div>
  );
}
