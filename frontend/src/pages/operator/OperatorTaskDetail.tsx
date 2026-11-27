import { useCallback, useState, type ReactNode } from 'react';
import type {
  Attempt,
  AuditEvent,
  OperatorResult,
  OperatorTaskDetail as Detail,
  ReconciliationRun,
} from '../../api/types';
import { useApi } from '../../auth/AuthContext';
import {
  Badge,
  BusinessStatusBadge,
  CopyableId,
  DateTime,
  EmptyState,
  ErrorState,
  Facts,
  LoadingState,
  PageHeader,
  RefreshButton,
} from '../../components/ui';
import { useAsync, type AsyncResult } from '../../hooks/useAsync';
import {
  ATTEMPT_OUTCOME_LABELS,
  ATTEMPT_TRIGGER_LABELS,
  AUDIT_EVENT_LABELS,
  DELIVERY_STATUS_LABELS,
  DISCREPANCY_LABELS,
  INCIDENT_CLOSE_CODE_LABELS,
  INCIDENT_OPEN_REASON_LABELS,
  INCIDENT_STATE_LABELS,
  OUTBOX_STATUS_LABELS,
  RECEIPT_OUTCOME_LABELS,
  RECONCILIATION_ERROR_LABELS,
  RECONCILIATION_STATUS_LABELS,
  RESULT_STATUS_LABELS,
  ROLE_LABELS,
  label,
} from '../../i18n/labels';
import { href } from '../../routing/router';
import { ReconcileAction, ResolveAction, RetryAction } from './Actions';

/** Секция карточки со своим состоянием загрузки/ошибки. */
function Section<T>({
  title,
  id,
  result,
  children,
}: {
  title: string;
  id: string;
  result: AsyncResult<T>;
  children: (data: T) => ReactNode;
}) {
  const { state, reload, refreshing } = result;
  return (
    <section className="card section" aria-labelledby={id}>
      <div className="section__header">
        <h2 id={id}>{title}</h2>
        <RefreshButton className="btn btn--ghost btn--xs" onClick={reload} busy={refreshing} />
      </div>
      {state.status === 'loading' && <LoadingState />}
      {state.status === 'error' && <ErrorState error={state.error} onRetry={reload} busy={refreshing} />}
      {state.data !== undefined && children(state.data)}
    </section>
  );
}

function TechDetails({ summary = 'Технические подробности', children }: { summary?: string; children: ReactNode }) {
  return (
    <details className="tech">
      <summary>{summary}</summary>
      <div className="tech__body">{children}</div>
    </details>
  );
}

function CodeNote({ code }: { code: string | null | undefined }) {
  return code ? <code className="code-note">{code}</code> : null;
}

function TaskFacts({ detail }: { detail: Detail }) {
  const { task, delivery } = detail;
  return (
    <>
      <p className="status-line">
        <BusinessStatusBadge status={task.businessStatus} executionConfirmed={task.executionConfirmed} short />
      </p>
      <p className="prewrap">{task.description}</p>
      <Facts
        items={[
          ['Инициатор', task.initiator.username],
          ['Доставка', label(DELIVERY_STATUS_LABELS, task.status)],
          ['Исполнение подтверждено', task.executionConfirmed ? <DateTime value={task.confirmedAt} /> : 'Нет'],
          ['Последний инцидент', task.latestIncidentState ? label(INCIDENT_STATE_LABELS, task.latestIncidentState) : '—'],
          ['Номер задания', <CopyableId value={task.taskId} label="номер задания" />],
          ['Бизнес-ключ', <CopyableId value={task.businessKey} label="бизнес-ключ" />],
          ['Создано', <DateTime value={task.createdAt} />],
          ['Обновлено', <DateTime value={task.updatedAt} />],
        ]}
      />
      <h3>Отправка во внешнюю систему</h3>
      {delivery ? (
        <>
          <Facts
            items={[
              ['Состояние', label(OUTBOX_STATUS_LABELS, delivery.status)],
              ['Попыток', String(delivery.attemptCount)],
              ['Следующая попытка не раньше', <DateTime value={delivery.availableAt} />],
              ['Приём подтверждён', <DateTime value={delivery.acknowledgedAt} />],
              ['Последняя ошибка', delivery.lastErrorCode ? <CodeNote code={delivery.lastErrorCode} /> : '—'],
            ]}
          />
          {delivery.lastErrorDetail && (
            <TechDetails>
              <p className="break">{delivery.lastErrorDetail}</p>
            </TechDetails>
          )}
        </>
      ) : (
        <p className="muted">Запись отправки не найдена.</p>
      )}
    </>
  );
}

/**
 * Краткое состояние для разбора: бизнес-статус, доставка, подтверждение и открытый инцидент. Стоит в начале
 * карточки (до действий), поэтому на mobile оператору не нужно листать описание и журналы, чтобы решить, что делать.
 */
function Summary({ detail, result }: { detail: Detail | undefined; result: OperatorResult | undefined }) {
  if (!detail) return null;
  const { task, delivery } = detail;
  const open = result?.incidents.find((i) => i.state === 'OPEN');
  return (
    <section className="card section summary" aria-labelledby="sec-summary">
      <h2 id="sec-summary">Кратко</h2>
      <p className="status-line">
        <BusinessStatusBadge status={task.businessStatus} executionConfirmed={task.executionConfirmed} short />
      </p>
      <Facts
        items={[
          ['Доставка', delivery ? label(OUTBOX_STATUS_LABELS, delivery.status) : label(DELIVERY_STATUS_LABELS, task.status)],
          ['Исполнение', task.executionConfirmed ? 'Подтверждено внешней системой' : 'Не подтверждено'],
          [
            'Открытый инцидент',
            open ? (
              <>
                {label(INCIDENT_OPEN_REASON_LABELS, open.openReason)} · с <DateTime value={open.openedAt} />
              </>
            ) : result ? (
              'Нет'
            ) : (
              '—'
            ),
          ],
          ...(delivery?.lastErrorCode
            ? ([['Последняя ошибка', <CodeNote code={delivery.lastErrorCode} />]] as Array<[string, ReactNode]>)
            : []),
        ]}
      />
    </section>
  );
}

function ResultFacts({ result }: { result: OperatorResult }) {
  const c = result.confirmedCompletion;
  return (
    <>
      <div className="split">
        <div className={c.confirmed ? 'callout callout--success' : 'callout'}>
          <h3>Подтверждённое исполнение</h3>
          {c.confirmed ? (
            <>
              <p>
                <Badge tone="success">
                  <span className="badge__icon" aria-hidden="true">
                    ✓
                  </span>
                  Подтверждено
                </Badge>
              </p>
              <Facts
                items={[
                  ['Когда', <DateTime value={c.confirmedAt} />],
                  ['Сообщение', c.messageId ? <CopyableId value={c.messageId} label="сообщение" /> : '—'],
                ]}
              />
            </>
          ) : (
            <p>Не подтверждено: внешняя система ещё не прислала корректный «завершено».</p>
          )}
        </div>
        <div className="callout">
          <h3>Текущий внешний результат</h3>
          <p className="muted small">Последнее принятое сообщение по порядку получения. Само по себе не подтверждает исполнение.</p>
          {result.currentResult ? (
            <Facts
              items={[
                ['Статус', label(RESULT_STATUS_LABELS, result.currentResult.resultStatus)],
                ['Создан внешней системой', <DateTime value={result.currentResult.externalCreatedAt} />],
                ['Пояснение', result.currentResult.details ? <span className="prewrap">{result.currentResult.details}</span> : '—'],
              ]}
            />
          ) : (
            <p>Результатов ещё не поступало.</p>
          )}
        </div>
      </div>

      <h3>Инциденты</h3>
      {result.incidents.length === 0 ? (
        <p className="muted">Инцидентов не было.</p>
      ) : (
        <ul className="plain-list">
          {result.incidents.map((i) => (
            <li key={i.incidentId} className="incident" data-incident-state={i.state}>
              <p>
                <Badge tone={i.state === 'OPEN' ? 'danger' : i.state === 'AUTO_CLOSED' ? 'neutral' : 'warning'}>
                  {label(INCIDENT_STATE_LABELS, i.state)}
                </Badge>{' '}
                Поколение {i.generation} · {label(INCIDENT_OPEN_REASON_LABELS, i.openReason)} · открыт{' '}
                <DateTime value={i.openedAt} />
              </p>
              {i.closedAt && (
                <p className="muted small">
                  Закрыт <DateTime value={i.closedAt} />
                  {i.closeCode && <> ({label(INCIDENT_CLOSE_CODE_LABELS, i.closeCode)})</>}
                  {i.closedBy && <> · оператор {i.closedBy}</>}
                </p>
              )}
              {i.closeReason && <p className="small">Причина: <span className="prewrap">{i.closeReason}</span></p>}
            </li>
          ))}
        </ul>
      )}

      <TechDetails summary={`Входящие вызовы с результатом (${result.receipts.length})`}>
        {result.receipts.length === 0 ? (
          <p className="muted">Вызовов не было.</p>
        ) : (
          <ul className="plain-list small">
            {result.receipts.map((r) => (
              <li key={r.arrivalSeq}>
                №{r.arrivalSeq} · <DateTime value={r.receivedAt} /> · {label(RECEIPT_OUTCOME_LABELS, r.outcome)} (HTTP{' '}
                {r.httpStatus}){r.resultStatus && <> · {label(RESULT_STATUS_LABELS, r.resultStatus)}</>}
              </li>
            ))}
          </ul>
        )}
      </TechDetails>
    </>
  );
}

function AttemptList({ attempts }: { attempts: Attempt[] }) {
  if (attempts.length === 0) return <EmptyState>Попыток доставки ещё не было.</EmptyState>;
  return (
    <ol className="timeline" aria-label="Попытки доставки">
      {attempts.map((a) => (
        <li key={a.attemptId} className="timeline__item" data-trigger={a.trigger} data-outcome={a.outcome}>
          <p>
            <strong>Попытка {a.attemptNumber}</strong> · {label(ATTEMPT_TRIGGER_LABELS, a.trigger)} ·{' '}
            <Badge tone={a.outcome === 'ACKNOWLEDGED' ? 'info' : a.outcome === 'IN_PROGRESS' ? 'neutral' : 'warning'}>
              {label(ATTEMPT_OUTCOME_LABELS, a.outcome)}
            </Badge>
          </p>
          <p className="muted small">
            Начата <DateTime value={a.startedAt} />
            {a.finishedAt && (
              <>
                {' '}
                · завершена <DateTime value={a.finishedAt} />
              </>
            )}
            {a.httpStatus !== null && <> · HTTP {a.httpStatus}</>}
          </p>
          <TechDetails>
            <Facts
              items={[
                ['ID попытки', <CopyableId value={a.attemptId} label="ID попытки" />],
                ['Код ошибки', a.errorCode ? <CodeNote code={a.errorCode} /> : '—'],
                ['Пояснение', a.errorDetail ? <span className="break">{a.errorDetail}</span> : '—'],
                ['Исход (код)', <CodeNote code={a.outcome} />],
              ]}
            />
          </TechDetails>
        </li>
      ))}
    </ol>
  );
}

function actorText(e: AuditEvent): string {
  if (!e.actor.username) return 'Система';
  return `${e.actor.username}${e.actor.role ? ` (${label(ROLE_LABELS, e.actor.role)})` : ''}`;
}

function AuditList({ events }: { events: AuditEvent[] }) {
  if (events.length === 0) return <EmptyState>Событий нет.</EmptyState>;
  return (
    <ol className="timeline" aria-label="Журнал событий">
      {events.map((e) => {
        const reason = e.details && typeof e.details.reason === 'string' ? e.details.reason : null;
        return (
          <li key={e.eventId} className="timeline__item" data-event-type={e.eventType}>
            <p>
              <strong>{label(AUDIT_EVENT_LABELS, e.eventType)}</strong>
            </p>
            <p className="muted small">
              <DateTime value={e.occurredAt} /> · <span data-actor>{actorText(e)}</span>
            </p>
            {reason && (
              <p className="small">
                Причина: <span className="prewrap" data-reason>{reason}</span>
              </p>
            )}
            {e.details && Object.keys(e.details).length > 0 && (
              <TechDetails>
                <Facts
                  items={Object.entries(e.details).map(([k, v]) => [
                    k,
                    <span className="break">{typeof v === 'string' ? v : JSON.stringify(v)}</span>,
                  ])}
                />
              </TechDetails>
            )}
          </li>
        );
      })}
    </ol>
  );
}

function RunView({ run }: { run: ReconciliationRun }) {
  const tone = run.status === 'MATCHED' ? 'info' : run.status === 'DISCREPANCIES_FOUND' ? 'warning' : 'danger';
  return (
    <div className="run" data-run-status={run.status}>
      <p>
        <Badge tone={tone}>{label(RECONCILIATION_STATUS_LABELS, run.status)}</Badge>{' '}
        <span className="muted small">
          <DateTime value={run.finishedAt ?? run.startedAt} />
          {run.operator && <> · {run.operator}</>}
        </span>
      </p>
      {run.errorCode && (
        <p className="small">
          {label(RECONCILIATION_ERROR_LABELS, run.errorCode)}
          {run.externalHttpStatus !== null && <> (HTTP {run.externalHttpStatus})</>}
        </p>
      )}
      {run.discrepancies && run.discrepancies.length > 0 && (
        <ul className="discrepancies">
          {run.discrepancies.map((d, index) => (
            <li key={`${d.code}-${index}`}>
              {label(DISCREPANCY_LABELS, d.code)} <CodeNote code={d.code} />
            </li>
          ))}
        </ul>
      )}
      <TechDetails summary="Снимки состояния обеих систем">
        <p className="small muted">Локальный снимок</p>
        <pre className="snapshot">{JSON.stringify(run.localSnapshot, null, 2)}</pre>
        <p className="small muted">Снимок внешней системы</p>
        <pre className="snapshot">{run.externalSnapshot ? JSON.stringify(run.externalSnapshot, null, 2) : '—'}</pre>
      </TechDetails>
    </div>
  );
}

export function OperatorTaskDetail({ taskId }: { taskId: string }) {
  const api = useApi();
  const [version, setVersion] = useState(0);
  const [notice, setNotice] = useState<string | null>(null);
  const bump = useCallback(() => setVersion((v) => v + 1), []);

  const task = useAsync(async (s) => (await api.operator.task(taskId, s)).data, [api, taskId, version]);
  const result = useAsync(async (s) => (await api.operator.result(taskId, s)).data, [api, taskId, version]);
  const attempts = useAsync(async (s) => (await api.operator.attempts(taskId, s)).data.attempts, [api, taskId, version]);
  const audit = useAsync(async (s) => (await api.operator.audit(taskId, s)).data.events, [api, taskId, version]);
  const runs = useAsync(async (s) => (await api.operator.reconciliations(taskId, s)).data, [api, taskId, version]);

  const onAction = useCallback(
    (message: string) => {
      setNotice(message);
      bump();
    },
    [bump],
  );

  const detail = task.state.data;
  const incidents = result.state.data?.incidents;
  const confirmed = detail?.task.executionConfirmed ?? false;
  const canRetry = !!detail?.delivery && (detail.delivery.status === 'PARKED' || detail.delivery.status === 'PENDING') && !confirmed;
  const hasOpenIncident = incidents ? incidents.some((i) => i.state === 'OPEN') : detail?.task.latestIncidentState === 'OPEN';
  const canResolve = hasOpenIncident && !confirmed;

  return (
    <div className="page">
      <p className="breadcrumbs">
        <a href={href('operator', 'incidents')}>← Очередь проблем</a> · <a href={href('operator', 'tasks')}>Все задания</a>
      </p>
      <PageHeader title={detail ? detail.task.title : 'Задание'}>
        <button type="button" className="btn btn--secondary btn--sm" onClick={bump}>
          Обновить всё
        </button>
      </PageHeader>
      <div aria-live="polite" role="status" className="live-region">
        {notice && <p className="notice">{notice}</p>}
      </div>

      {/*
        Порядок DOM = порядок чтения и Tab: краткое состояние → действия → подробности → длинные журналы.
        На desktop те же блоки раскладываются grid-областями в две колонки без смены порядка DOM.
      */}
      <div className="detail-grid">
        <div className="detail-grid__summary">
          <Summary detail={detail} result={result.state.data} />
        </div>
        <div className="detail-grid__actions">
          <section className="card section" aria-labelledby="sec-actions">
            <h2 id="sec-actions">Действия</h2>
            {!detail && task.state.status === 'loading' && <LoadingState />}
            {detail && (
              <>
                {canRetry ? (
                  <RetryAction taskId={taskId} onDone={onAction} />
                ) : (
                  <p className="muted small">
                    Ручной повтор недоступен:{' '}
                    {confirmed
                      ? 'исполнение уже подтверждено.'
                      : detail.delivery?.status === 'ACKNOWLEDGED'
                        ? 'внешняя система уже приняла доставку.'
                        : detail.delivery?.status === 'IN_PROGRESS'
                          ? 'доставка выполняется сейчас.'
                          : 'нет остановленной доставки.'}
                  </p>
                )}
                {canResolve ? (
                  <ResolveAction taskId={taskId} onDone={onAction} />
                ) : (
                  <p className="muted small">
                    Закрытие без результата недоступно: {confirmed ? 'исполнение подтверждено.' : 'нет открытого инцидента.'}
                  </p>
                )}
              </>
            )}
            <ReconcileAction
              taskId={taskId}
              onDone={(run) => onAction(`Сверка выполнена: ${label(RECONCILIATION_STATUS_LABELS, run.status)}. Ничего не исправлено.`)}
            />
          </section>
        </div>
        <div className="detail-grid__main stack">
          <Section title="Задание и доставка" id="sec-task" result={task}>
            {(d) => <TaskFacts detail={d} />}
          </Section>
          <Section title="Результат и инциденты" id="sec-result" result={result}>
            {(r) => <ResultFacts result={r} />}
          </Section>
          <Section title="Попытки доставки" id="sec-attempts" result={attempts}>
            {(a) => <AttemptList attempts={a} />}
          </Section>
          <Section title="Журнал событий" id="sec-audit" result={audit}>
            {(e) => <AuditList events={e} />}
          </Section>
        </div>
        <div className="detail-grid__history">
          <Section title="История сверок" id="sec-runs" result={runs}>
            {(list) =>
              list.length === 0 ? (
                <EmptyState>Сверок ещё не было.</EmptyState>
              ) : (
                <ol className="plain-list" aria-label="Сверки">
                  {list.map((run) => (
                    <li key={run.runId}>
                      <RunView run={run} />
                    </li>
                  ))}
                </ol>
              )
            }
          </Section>
        </div>
      </div>
    </div>
  );
}
