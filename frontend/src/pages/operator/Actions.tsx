import { useCallback, useId, useRef, useState, type FormEvent } from 'react';
import { ApiError } from '../../api/client';
import type { ReasonPayload } from '../../api/endpoints';
import type { ManualRetryResponse, ReconciliationRun, ResolveResponse } from '../../api/types';
import { useApi } from '../../auth/AuthContext';
import { Dialog } from '../../components/Dialog';
import { useIdempotentAction, type SubmitOutcome } from '../../hooks/useIdempotentAction';
import { describeError, fieldErrors } from '../../i18n/errors';

export const REASON_MAX = 500;
const sameReason = (a: ReasonPayload, b: ReasonPayload) => a.reason === b.reason;
const normalizeReason = (s: string) => s.normalize('NFC').replace(/\r\n?/g, '\n').trim();

function reasonError(reason: string): string | null {
  if (reason === '') return 'Укажите причину';
  if (Array.from(reason).length > REASON_MAX) return `Не более ${REASON_MAX} символов`;
  return null;
}

function isConflict(error: unknown): boolean {
  return error instanceof ApiError && error.kind === 'http' && error.status === 409;
}

/** Карточку обновляем после окончательного исхода: успеха или конфликта состояния. */
function finalMessage<R>(outcome: SubmitOutcome<R>, success: (r: R) => string): string | null {
  if (typeof outcome !== 'object') return null;
  if (outcome.phase === 'succeeded' && outcome.result) return success(outcome.result);
  if (isConflict(outcome.error)) return `Действие не выполнено: ${describeError(outcome.error)}. Карточка обновлена.`;
  return null;
}

const RETRY_SUCCESS = (r: ManualRetryResponse) =>
  r.replayed
    ? 'Ручной повтор уже был запланирован ранее (безопасный повтор запроса).'
    : 'Ручной повтор запланирован: новая попытка доставки будет выполнена автоматически. Выполнение пока не подтверждено.';
const RESOLVE_SUCCESS = (r: ResolveResponse) =>
  `${r.replayed ? 'Инцидент уже был закрыт этим действием ранее.' : 'Инцидент закрыт без результата.'} Исполнение не подтверждено.`;

/** onDone получает текст итога для страницы (форма действия может исчезнуть после обновления карточки). */
export type ActionDone = (message: string) => void;

function ReasonField({
  id,
  value,
  onChange,
  error,
  readOnly,
}: {
  id: string;
  value: string;
  onChange: (v: string) => void;
  error: string | null | undefined;
  readOnly: boolean;
}) {
  const length = Array.from(normalizeReason(value)).length;
  return (
    <div className="field">
      <label htmlFor={id}>Причина (обязательно)</label>
      <textarea
        id={id}
        rows={3}
        value={value}
        readOnly={readOnly}
        aria-invalid={error ? true : undefined}
        aria-describedby={`${id}-error ${id}-count`}
        onChange={(e) => onChange(e.target.value)}
      />
      <div className="field__meta">
        <span id={`${id}-error`} className="field__error">
          {error}
        </span>
        <span id={`${id}-count`} className={length > REASON_MAX ? 'counter counter--over' : 'counter'}>
          {length} / {REASON_MAX}
        </span>
      </div>
    </div>
  );
}

/** Общая часть ручного повтора и закрытия: неизвестный исход, конфликт, окончательная ошибка. */
function IntentFeedback({
  phase,
  error,
  onRetrySame,
  onDiscard,
  what,
}: {
  phase: string;
  error: unknown;
  onRetrySame: () => void;
  onDiscard: () => void;
  what: string;
}) {
  if (phase === 'unknown') {
    return (
      <div className="callout callout--warning" role="alert">
        <p>
          <strong>Результат действия неизвестен.</strong> Ответ не получен ({describeError(error)}). Повтор использует тот
          же ключ — действие не выполнится дважды.
        </p>
        <div className="actions">
          <button type="button" className="btn btn--primary btn--sm" onClick={onRetrySame}>
            Повторить то же действие
          </button>
          <button type="button" className="btn btn--secondary btn--sm" onClick={onDiscard}>
            Отказаться от восстановления
          </button>
        </div>
      </div>
    );
  }
  if (phase === 'failed') {
    return (
      <div className="callout callout--danger" role="alert">
        <p>
          <strong>{what} не выполнено.</strong> {describeError(error)}
        </p>
        {isConflict(error) && <p>Карточка обновлена — ниже показаны действия, допустимые для текущего состояния.</p>}
      </div>
    );
  }
  return null;
}

export function RetryAction({ taskId, onDone }: { taskId: string; onDone: ActionDone }) {
  const api = useApi();
  const fieldId = useId();
  const [reason, setReason] = useState('');
  const [localError, setLocalError] = useState<string | null>(null);
  const send = useCallback(
    async (key: string, p: ReasonPayload): Promise<ManualRetryResponse> => (await api.operator.retry(taskId, key, p)).data,
    [api, taskId],
  );
  const { state, submit, retrySame, discard } = useIdempotentAction(send, sameReason);
  const locked = state.phase === 'sending' || state.phase === 'unknown';

  const run = async (p: ReasonPayload | null) => {
    const message = finalMessage(p ? await submit(p) : await retrySame(), RETRY_SUCCESS);
    if (message) onDone(message);
  };

  const onSubmit = async (event: FormEvent) => {
    event.preventDefault();
    if (locked) return;
    const normalized = normalizeReason(reason);
    const err = reasonError(normalized);
    setLocalError(err);
    if (err) return;
    await run({ reason: normalized });
  };

  return (
    <form className="action" onSubmit={(e) => void onSubmit(e)} noValidate aria-labelledby={`${fieldId}-title`}>
      <h3 id={`${fieldId}-title`}>Ручной повтор доставки</h3>
      <p className="muted">
        Действие только планирует новую попытку доставки того же задания. Это не новое задание и не подтверждение
        выполнения: результат по-прежнему должна прислать внешняя система.
      </p>
      <ReasonField
        id={fieldId}
        value={reason}
        onChange={(v) => {
          setReason(v);
          setLocalError(null);
        }}
        error={localError ?? fieldErrors(state.error).reason}
        readOnly={locked}
      />
      <div aria-live="polite">
        {state.phase === 'succeeded' && state.result && <p className="callout callout--info">{RETRY_SUCCESS(state.result)}</p>}
        <IntentFeedback
          phase={state.phase}
          error={state.error}
          onRetrySame={() => void run(null)}
          onDiscard={discard}
          what="Повтор"
        />
      </div>
      {state.phase !== 'unknown' && (
        <button type="submit" className="btn btn--primary" aria-disabled={state.phase === 'sending' || undefined}>
          {state.phase === 'sending' ? 'Отправка…' : 'Запланировать повтор'}
        </button>
      )}
    </form>
  );
}

export function ResolveAction({ taskId, onDone }: { taskId: string; onDone: ActionDone }) {
  const api = useApi();
  const fieldId = useId();
  const [reason, setReason] = useState('');
  const [localError, setLocalError] = useState<string | null>(null);
  const [confirming, setConfirming] = useState(false);
  /** Безопасный начальный фокус диалога: «Отмена», а не необратимое подтверждение. */
  const cancelRef = useRef<HTMLButtonElement>(null);
  const send = useCallback(
    async (key: string, p: ReasonPayload): Promise<ResolveResponse> => (await api.operator.resolve(taskId, key, p)).data,
    [api, taskId],
  );
  const { state, submit, retrySame, discard } = useIdempotentAction(send, sameReason);
  const locked = state.phase === 'sending' || state.phase === 'unknown';

  const run = async (p: ReasonPayload | null) => {
    const message = finalMessage(p ? await submit(p) : await retrySame(), RESOLVE_SUCCESS);
    if (message) onDone(message);
  };

  const onSubmit = (event: FormEvent) => {
    event.preventDefault();
    if (locked) return;
    const err = reasonError(normalizeReason(reason));
    setLocalError(err);
    if (!err) setConfirming(true);
  };

  return (
    <form className="action" onSubmit={onSubmit} noValidate aria-labelledby={`${fieldId}-title`}>
      <h3 id={`${fieldId}-title`}>Закрыть инцидент без результата</h3>
      <p className="muted">
        Используйте, если проблему нельзя решить повтором. Внешний результат не создаётся, задание не станет
        «Выполнено» и не попадёт в отчёт выполненных инициатора.
      </p>
      <ReasonField
        id={fieldId}
        value={reason}
        onChange={(v) => {
          setReason(v);
          setLocalError(null);
        }}
        error={localError ?? fieldErrors(state.error).reason}
        readOnly={locked}
      />
      <div aria-live="polite">
        {state.phase === 'succeeded' && state.result && <p className="callout callout--warning">{RESOLVE_SUCCESS(state.result)}</p>}
        <IntentFeedback
          phase={state.phase}
          error={state.error}
          onRetrySame={() => void run(null)}
          onDiscard={discard}
          what="Закрытие"
        />
      </div>
      {state.phase !== 'unknown' && (
        <button type="submit" className="btn btn--danger" aria-disabled={state.phase === 'sending' || undefined}>
          {state.phase === 'sending' ? 'Отправка…' : 'Закрыть без результата…'}
        </button>
      )}
      {confirming && (
        <Dialog
          title="Закрыть инцидент без результата?"
          onClose={() => setConfirming(false)}
          initialFocus={cancelRef}
          describedBy={`${fieldId}-warning`}
        >
          <div className="callout callout--warning" id={`${fieldId}-warning`}>
            <p>
              <strong>Внешний результат не создаётся.</strong> Инициатор увидит «Проблема закрыта без подтверждения
              результата»; в отчёт выполненных задание не попадёт.
            </p>
          </div>
          <p>
            Причина: <q className="prewrap">{normalizeReason(reason)}</q>
          </p>
          <div className="actions">
            <button
              type="button"
              className="btn btn--danger"
              onClick={() => {
                setConfirming(false);
                void run({ reason: normalizeReason(reason) });
              }}
            >
              Подтверждаю: закрыть без результата
            </button>
            <button type="button" className="btn btn--secondary" ref={cancelRef} onClick={() => setConfirming(false)}>
              Отмена
            </button>
          </div>
        </Dialog>
      )}
    </form>
  );
}

export function ReconcileAction({ taskId, onDone }: { taskId: string; onDone: (run: ReconciliationRun) => void }) {
  const api = useApi();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const busyRef = useRef(false);

  const run = async () => {
    if (busyRef.current) return;
    busyRef.current = true;
    setBusy(true);
    setError(null);
    try {
      const { data } = await api.operator.reconcile(taskId);
      onDone(data);
    } catch (e) {
      setError(e);
    } finally {
      busyRef.current = false;
      setBusy(false);
    }
  };

  return (
    <div className="action">
      <h3>Сверка с внешней системой</h3>
      <p className="muted">Сверка только сравнивает состояние двух систем и сохраняет снимок. Она ничего не исправляет.</p>
      <div aria-live="polite">
        {error !== null && (
          <p className="callout callout--danger" role="alert">
            Сверка не запущена: {describeError(error)}
          </p>
        )}
      </div>
      <button type="button" className="btn btn--secondary" onClick={() => void run()} aria-disabled={busy || undefined} aria-busy={busy || undefined}>
        {busy ? 'Сверка…' : 'Сверить с внешней системой'}
      </button>
    </div>
  );
}
