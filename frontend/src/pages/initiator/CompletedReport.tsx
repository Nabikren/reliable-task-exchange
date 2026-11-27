import { useApi } from '../../auth/AuthContext';
import {
  DateTime,
  EmptyState,
  PagedState,
  PageHeader,
  Pagination,
  RefreshButton,
} from '../../components/ui';
import { usePagedList } from '../../hooks/usePagedList';
import { href } from '../../routing/router';

const PAGE_SIZE = 20;

export function CompletedReport() {
  const api = useApi();
  const list = usePagedList(
    async (page, signal) => (await api.initiator.completed(page, PAGE_SIZE, signal)).data,
    [api],
  );
  const { state, reload, refreshing } = list;

  return (
    <section className="page" aria-labelledby="page-title">
      <PageHeader title="Отчёт выполненных">
        <RefreshButton onClick={reload} busy={refreshing} />
      </PageHeader>
      <p className="lead">
        Здесь только задания, исполнение которых подтвердила внешняя система. Принятые, но ещё не выполненные задания и
        проблемы, закрытые оператором без результата, сюда не попадают.
      </p>
      <PagedState list={list} />
      {state.data && state.data.items.length === 0 && (
        <EmptyState>
          <p>Подтверждённых выполненных заданий пока нет.</p>
        </EmptyState>
      )}
      {state.data && state.data.items.length > 0 && (
        <>
          <table className="table">
            <caption className="visually-hidden">Подтверждённые выполненные задания</caption>
            <thead>
              <tr>
                <th scope="col">Задание</th>
                <th scope="col">Подтверждено</th>
                <th scope="col">Результат</th>
              </tr>
            </thead>
            <tbody>
              {state.data.items.map((t) => (
                <tr key={t.taskId} data-task-id={t.taskId}>
                  <td data-label="Задание">
                    <a href={href('tasks', t.taskId)}>{t.title}</a>
                  </td>
                  <td data-label="Подтверждено">
                    <DateTime value={t.confirmedAt} />
                  </td>
                  <td data-label="Результат" className="prewrap">
                    {t.resultSummary ?? '—'}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <Pagination list={list} />
        </>
      )}
    </section>
  );
}
