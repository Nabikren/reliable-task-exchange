import { useApi } from '../../auth/AuthContext';
import {
  BusinessStatusBadge,
  DateTime,
  EmptyState,
  PagedState,
  PageHeader,
  Pagination,
  RefreshButton,
} from '../../components/ui';
import { usePagedList } from '../../hooks/usePagedList';
import { INITIATOR_PROGRESS_HINTS, label } from '../../i18n/labels';
import { href } from '../../routing/router';

const PAGE_SIZE = 20;

export function MyTasks() {
  const api = useApi();
  const list = usePagedList(
    async (page, signal) => (await api.initiator.list(page, PAGE_SIZE, signal)).data,
    [api],
  );
  const { state, reload, refreshing } = list;

  return (
    <section className="page" aria-labelledby="page-title">
      <PageHeader title="Мои задания">
        <RefreshButton onClick={reload} busy={refreshing} />
        <a className="btn btn--primary btn--sm" href={href('tasks', 'new')}>
          Создать задание
        </a>
      </PageHeader>
      <PagedState list={list} />
      {state.data && state.data.items.length === 0 && (
        <EmptyState>
          <p>У вас пока нет заданий.</p>
          <a href={href('tasks', 'new')}>Создать первое задание</a>
        </EmptyState>
      )}
      {state.data && state.data.items.length > 0 && (
        <>
          <p className="muted">Всего: {state.data.totalItems}. Новые сверху.</p>
          <ul className="card-list" aria-label="Список заданий">
            {state.data.items.map((t) => (
              <li key={t.taskId} className="card card--row" data-task-id={t.taskId}>
                <div className="card--row__main">
                  <a className="task-link" href={href('tasks', t.taskId)}>
                    {t.title}
                  </a>
                  <span className="muted small">
                    Создано <DateTime value={t.createdAt} />
                  </span>
                </div>
                <div className="card--row__status">
                  <BusinessStatusBadge status={t.businessStatus} executionConfirmed={t.executionConfirmed} />
                  {t.businessStatus === 'IN_PROGRESS' && (
                    <span className="muted small">{label(INITIATOR_PROGRESS_HINTS, t.status)}</span>
                  )}
                </div>
              </li>
            ))}
          </ul>
          <Pagination list={list} />
        </>
      )}
    </section>
  );
}
