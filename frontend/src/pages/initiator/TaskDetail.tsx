import { useEffect } from 'react';
import type { InitiatorTask } from '../../api/types';
import { useApi } from '../../auth/AuthContext';
import {
  BusinessStatusBadge,
  CopyableId,
  DateTime,
  ErrorState,
  Facts,
  LoadingState,
  PageHeader,
  RefreshButton,
} from '../../components/ui';
import { useAsync } from '../../hooks/useAsync';
import { INITIATOR_PROGRESS_HINTS, label } from '../../i18n/labels';
import { href } from '../../routing/router';

export const AUTO_REFRESH_MS = 5000;

function Outcome({ task }: { task: InitiatorTask }) {
  if (task.businessStatus === 'COMPLETED' && task.executionConfirmed) {
    return (
      <div className="callout callout--success">
        <h2>Выполнено</h2>
        <p>Внешняя система подтвердила исполнение.</p>
        <Facts
          items={[
            ['Подтверждено', <DateTime value={task.confirmedAt} />],
            ['Результат', task.resultSummary ? <span className="prewrap">{task.resultSummary}</span> : '—'],
          ]}
        />
      </div>
    );
  }
  if (task.businessStatus === 'CLOSED_WITHOUT_RESULT') {
    return (
      <div className="callout callout--warning">
        <h2>Проблема закрыта без подтверждения результата</h2>
        <p>
          Оператор закрыл проблему, но внешняя система не подтвердила исполнение. Это не означает, что задание
          выполнено, и оно не попадает в отчёт выполненных.
        </p>
      </div>
    );
  }
  if (task.businessStatus === 'ACTION_REQUIRED') {
    return (
      <div className="callout callout--danger">
        <h2>Возникла проблема</h2>
        <p>Её разбирает оператор. Повторно создавать задание не нужно: статус обновится здесь.</p>
      </div>
    );
  }
  if (task.businessStatus === 'IN_PROGRESS') {
    return (
      <div className="callout callout--info">
        <h2>В работе</h2>
        <p>{label(INITIATOR_PROGRESS_HINTS, task.status)}.</p>
        {task.status === 'DELIVERY_ACCEPTED' && (
          <p className="muted">Приём внешней системой ещё не означает выполнение — ждём подтверждённый результат.</p>
        )}
      </div>
    );
  }
  return (
    <div className="callout">
      <p>Состояние задания не распознано интерфейсом. Обратитесь к оператору.</p>
    </div>
  );
}

export function TaskDetail({ taskId }: { taskId: string }) {
  const api = useApi();
  const { state, reload, refreshing } = useAsync(
    async (signal) => (await api.initiator.get(taskId, signal)).data,
    [api, taskId],
  );
  const active = state.data?.businessStatus === 'IN_PROGRESS' || state.data?.businessStatus === 'ACTION_REQUIRED';

  useEffect(() => {
    if (!active) return;
    const timer = setInterval(reload, AUTO_REFRESH_MS);
    return () => clearInterval(timer);
  }, [active, reload]);

  return (
    <section className="page" aria-labelledby="page-title">
      <p className="breadcrumbs">
        <a href={href('tasks')}>← Мои задания</a>
      </p>
      <PageHeader title={state.data ? state.data.title : 'Задание'}>
        <RefreshButton onClick={reload} busy={refreshing} />
      </PageHeader>
      {state.status === 'loading' && <LoadingState />}
      {state.status === 'error' && <ErrorState error={state.error} onRetry={reload} />}
      {state.data && (
        <div className="stack">
          <div className="card">
            <p className="status-line" aria-live="polite">
              <BusinessStatusBadge status={state.data.businessStatus} executionConfirmed={state.data.executionConfirmed} />
            </p>
            <Outcome task={state.data} />
            {active && (
              <p className="muted small">Статус обновляется автоматически каждые {AUTO_REFRESH_MS / 1000} с.</p>
            )}
          </div>
          <div className="card">
            <h2>Описание</h2>
            <p className="prewrap">{state.data.description}</p>
            <Facts
              items={[
                ['Номер задания', <CopyableId value={state.data.taskId} label="номер задания" />],
                ['Создано', <DateTime value={state.data.createdAt} />],
                ['Обновлено', <DateTime value={state.data.updatedAt} />],
              ]}
            />
          </div>
        </div>
      )}
    </section>
  );
}
