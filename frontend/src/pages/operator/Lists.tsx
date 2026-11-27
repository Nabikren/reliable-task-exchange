import { useState } from 'react';
import { useApi } from '../../auth/AuthContext';
import {
  BusinessStatusBadge,
  CopyableId,
  DateTime,
  EmptyState,
  ErrorState,
  LoadingState,
  PageHeader,
  Pagination,
  RefreshButton,
} from '../../components/ui';
import { useAsync } from '../../hooks/useAsync';
import {
  DELIVERY_STATUS_LABELS,
  INCIDENT_OPEN_REASON_LABELS,
  INCIDENT_STATE_LABELS,
  RECEIPT_OUTCOME_LABELS,
  RESULT_STATUS_LABELS,
  label,
} from '../../i18n/labels';
import { href } from '../../routing/router';

const PAGE_SIZE = 20;

/** Стартовый экран оператора: открытые инциденты, старые первыми. */
export function IncidentQueue() {
  const api = useApi();
  const [page, setPage] = useState(0);
  const { state, reload, refreshing } = useAsync(
    async (signal) => (await api.operator.incidents(page, PAGE_SIZE, signal)).data,
    [api, page],
  );
  return (
    <section className="page" aria-labelledby="page-title">
      <PageHeader title="Очередь проблем">
        <RefreshButton onClick={reload} busy={refreshing} />
      </PageHeader>
      <p className="lead">Открытые инциденты доставки, самые старые сверху. Откройте задание, чтобы разобрать проблему.</p>
      {state.status === 'loading' && <LoadingState />}
      {state.status === 'error' && <ErrorState error={state.error} onRetry={reload} />}
      {state.data && state.data.items.length === 0 && (
        <EmptyState>
          <p>Открытых проблем нет.</p>
        </EmptyState>
      )}
      {state.data && state.data.items.length > 0 && (
        <>
          <p className="muted">Открыто: {state.data.totalItems}.</p>
          <ul className="card-list" aria-label="Открытые инциденты">
            {state.data.items.map((i) => (
              <li key={i.incidentId} className="card card--row card--attention" data-task-id={i.taskId}>
                <div className="card--row__main">
                  <a className="task-link" href={href('operator', 'tasks', i.taskId)}>
                    {i.title}
                  </a>
                  <span className="muted small">
                    Открыт <DateTime value={i.openedAt} /> · поколение {i.generation}
                  </span>
                </div>
                <div className="card--row__status">
                  <span className="badge badge--danger">
                    <span className="badge__icon" aria-hidden="true">
                      !
                    </span>
                    {label(INCIDENT_OPEN_REASON_LABELS, i.openReason)}
                  </span>
                  <span className="muted small">Доставка: {label(DELIVERY_STATUS_LABELS, i.deliveryStatus)}</span>
                </div>
              </li>
            ))}
          </ul>
          <Pagination page={page} totalPages={state.data.totalPages} onPage={setPage} />
        </>
      )}
    </section>
  );
}

export function AllTasks() {
  const api = useApi();
  const [page, setPage] = useState(0);
  const { state, reload, refreshing } = useAsync(
    async (signal) => (await api.operator.tasks(page, PAGE_SIZE, signal)).data,
    [api, page],
  );
  return (
    <section className="page" aria-labelledby="page-title">
      <PageHeader title="Все задания">
        <RefreshButton onClick={reload} busy={refreshing} />
      </PageHeader>
      {state.status === 'loading' && <LoadingState />}
      {state.status === 'error' && <ErrorState error={state.error} onRetry={reload} />}
      {state.data && state.data.items.length === 0 && (
        <EmptyState>
          <p>Заданий пока нет.</p>
        </EmptyState>
      )}
      {state.data && state.data.items.length > 0 && (
        <>
          <p className="muted">Всего: {state.data.totalItems}. Новые сверху.</p>
          <table className="table">
            <caption className="visually-hidden">Все задания</caption>
            <thead>
              <tr>
                <th scope="col">Задание</th>
                <th scope="col">Инициатор</th>
                <th scope="col">Бизнес-статус</th>
                <th scope="col">Доставка</th>
                <th scope="col">Инцидент</th>
                <th scope="col">Создано</th>
              </tr>
            </thead>
            <tbody>
              {state.data.items.map((t) => (
                <tr key={t.taskId} data-task-id={t.taskId}>
                  <td data-label="Задание">
                    <a href={href('operator', 'tasks', t.taskId)}>{t.title}</a>
                  </td>
                  <td data-label="Инициатор">{t.initiator.username}</td>
                  <td data-label="Бизнес-статус">
                    <BusinessStatusBadge status={t.businessStatus} executionConfirmed={t.executionConfirmed} short />
                  </td>
                  <td data-label="Доставка">{label(DELIVERY_STATUS_LABELS, t.status)}</td>
                  <td data-label="Инцидент">{t.latestIncidentState ? label(INCIDENT_STATE_LABELS, t.latestIncidentState) : '—'}</td>
                  <td data-label="Создано">
                    <DateTime value={t.createdAt} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <Pagination page={page} totalPages={state.data.totalPages} onPage={setPage} />
        </>
      )}
    </section>
  );
}

/** Компактный журнал входящих callback результатов (без тела запроса). */
export function Receipts() {
  const api = useApi();
  const [page, setPage] = useState(0);
  const { state, reload, refreshing } = useAsync(
    async (signal) => (await api.operator.receipts(page, PAGE_SIZE, signal)).data,
    [api, page],
  );
  return (
    <section className="page" aria-labelledby="page-title">
      <PageHeader title="Журнал результатов">
        <RefreshButton onClick={reload} busy={refreshing} />
      </PageHeader>
      <p className="lead">Каждый входящий вызов внешней системы с результатом, включая отклонённые. Тело запроса не показывается.</p>
      {state.status === 'loading' && <LoadingState />}
      {state.status === 'error' && <ErrorState error={state.error} onRetry={reload} />}
      {state.data && state.data.items.length === 0 && (
        <EmptyState>
          <p>Вызовов с результатами ещё не было.</p>
        </EmptyState>
      )}
      {state.data && state.data.items.length > 0 && (
        <>
          <table className="table table--compact">
            <caption className="visually-hidden">Входящие результаты</caption>
            <thead>
              <tr>
                <th scope="col">№</th>
                <th scope="col">Получено</th>
                <th scope="col">Исход</th>
                <th scope="col">Результат</th>
                <th scope="col">Задание</th>
              </tr>
            </thead>
            <tbody>
              {state.data.items.map((r) => (
                <tr key={r.arrivalSeq}>
                  <td data-label="№">{r.arrivalSeq}</td>
                  <td data-label="Получено">
                    <DateTime value={r.receivedAt} />
                  </td>
                  <td data-label="Исход">
                    {label(RECEIPT_OUTCOME_LABELS, r.outcome)} <span className="muted small">HTTP {r.httpStatus}</span>
                    {r.errorField && <span className="muted small"> · поле {r.errorField}</span>}
                  </td>
                  <td data-label="Результат">{r.resultStatus ? label(RESULT_STATUS_LABELS, r.resultStatus) : '—'}</td>
                  <td data-label="Задание">
                    {r.taskId ? (
                      <span className="inline-row">
                        <a href={href('operator', 'tasks', r.taskId)}>Открыть</a>
                        <CopyableId value={r.taskId} label="номер задания" />
                      </span>
                    ) : (
                      <span className="muted">не определено</span>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <Pagination page={page} totalPages={state.data.totalPages} onPage={setPage} />
        </>
      )}
    </section>
  );
}
