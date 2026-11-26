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

export function HealthIndicator({ title, state, checkedAt }: HealthIndicatorProps) {
  const time = checkedAt ? new Date(checkedAt).toLocaleTimeString('ru-RU') : null;
  return (
    <div className={`health health--${state.toLowerCase()}`} role="status" aria-label={`${title}: ${LABELS[state]}`}>
      <span className="health__dot" aria-hidden="true" />
      <span className="health__title">{title}</span>
      <span className="health__state">{LABELS[state]}</span>
      {time && <span className="health__time">проверено в {time}</span>}
    </div>
  );
}
