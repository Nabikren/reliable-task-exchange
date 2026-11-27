import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import type { CreateTaskResponse } from '../../api/types';
import type { TaskPayload } from '../../api/endpoints';
import { useApi } from '../../auth/AuthContext';
import { Dialog } from '../../components/Dialog';
import { BusinessStatusBadge, CopyableId, DateTime, PageHeader } from '../../components/ui';
import { useIdempotentAction } from '../../hooks/useIdempotentAction';
import { describeError, fieldErrors } from '../../i18n/errors';
import { href } from '../../routing/router';

export const TITLE_MAX = 200;
export const DESCRIPTION_MAX = 4000;

/** Та же нормализация, что у backend: NFC, CRLF/CR → LF, обрезка пробелов по краям. */
export function normalizePayload(title: string, description: string): TaskPayload {
  return {
    title: title.normalize('NFC').trim(),
    description: description.normalize('NFC').replace(/\r\n?/g, '\n').trim(),
  };
}

const codePoints = (s: string) => Array.from(s).length;
const samePayload = (a: TaskPayload, b: TaskPayload) => a.title === b.title && a.description === b.description;

function validate(p: TaskPayload): Record<string, string> {
  const errors: Record<string, string> = {};
  if (p.title === '') errors.title = 'Укажите название';
  else if (codePoints(p.title) > TITLE_MAX) errors.title = `Не более ${TITLE_MAX} символов`;
  if (p.description === '') errors.description = 'Опишите задание';
  else if (codePoints(p.description) > DESCRIPTION_MAX) errors.description = `Не более ${DESCRIPTION_MAX} символов`;
  return errors;
}

export function CreateTask() {
  const api = useApi();
  const [title, setTitle] = useState('');
  const [description, setDescription] = useState('');
  const [localErrors, setLocalErrors] = useState<Record<string, string>>({});
  const [confirmDiscard, setConfirmDiscard] = useState(false);

  const send = useCallback(
    async (key: string, payload: TaskPayload): Promise<CreateTaskResponse> => (await api.initiator.create(key, payload)).data,
    [api],
  );
  const { state, submit, retrySame, discard } = useIdempotentAction(send, samePayload);
  const { phase } = state;
  const locked = phase === 'sending' || phase === 'unknown';
  const serverErrors = phase === 'failed' ? fieldErrors(state.error) : {};
  const errors = { ...serverErrors, ...localErrors };
  const normalized = normalizePayload(title, description);

  const onSubmit = (event: FormEvent) => {
    event.preventDefault();
    if (locked) return;
    const v = validate(normalized);
    setLocalErrors(v);
    if (Object.keys(v).length > 0) return;
    void submit(normalized);
  };

  const titleInput = useRef<HTMLInputElement>(null);
  const focusTitleNext = useRef(false);
  useEffect(() => {
    if (phase === 'idle' && focusTitleNext.current) {
      focusTitleNext.current = false;
      titleInput.current?.focus();
    }
  }, [phase]);

  const startOver = () => {
    focusTitleNext.current = true;
    discard();
    setTitle('');
    setDescription('');
    setLocalErrors({});
  };

  // После успешного создания форма заменяется карточкой: фокус переводится на её заголовок, а не теряется в BODY.
  const resultHeading = useRef<HTMLHeadingElement>(null);
  const succeeded = phase === 'succeeded' && state.result !== null;
  useEffect(() => {
    if (succeeded) resultHeading.current?.focus();
  }, [succeeded]);

  if (phase === 'succeeded' && state.result) {
    const { task, replayed } = state.result;
    return (
      <section className="page" aria-labelledby="page-title">
        <PageHeader title="Новое задание" />
        <div className="card card--success">
          <h2 ref={resultHeading} tabIndex={-1} id="create-result-title">
            {replayed ? 'Задание уже было создано' : 'Задание создано'}
          </h2>
          {replayed && (
            <p className="muted">
              Сервер получил первую отправку раньше. Повтор с тем же ключом безопасен: второе задание не создано.
            </p>
          )}
          <p className="task-title">{task.title}</p>
          <p>
            <BusinessStatusBadge status={task.businessStatus} executionConfirmed={task.executionConfirmed} />
          </p>
          <p className="muted">
            Создано: <DateTime value={task.createdAt} /> · Номер: <CopyableId value={task.taskId} label="номер задания" />
          </p>
          <div className="actions">
            <a className="btn btn--primary" href={href('tasks', task.taskId)}>
              Открыть задание
            </a>
            <button type="button" className="btn btn--secondary" onClick={startOver}>
              Создать ещё одно
            </button>
          </div>
        </div>
      </section>
    );
  }

  return (
    <section className="page" aria-labelledby="page-title">
      <PageHeader title="Новое задание" />
      <form className="card form" onSubmit={onSubmit} noValidate aria-describedby="create-hint">
        <p id="create-hint" className="muted">
          Задание будет передано во внешнюю систему. «Выполнено» появится только после подтверждения результата.
        </p>
        <div className="field">
          <label htmlFor="task-title">Название</label>
          <input
            ref={titleInput}
            id="task-title"
            value={title}
            maxLength={TITLE_MAX * 2}
            readOnly={locked}
            aria-invalid={errors.title ? true : undefined}
            aria-describedby="task-title-count task-title-error"
            onChange={(e) => {
              setTitle(e.target.value);
              setLocalErrors((v) => ({ ...v, title: '' }));
            }}
          />
          <div className="field__meta">
            <span id="task-title-error" className="field__error">
              {errors.title}
            </span>
            <span id="task-title-count" className={codePoints(normalized.title) > TITLE_MAX ? 'counter counter--over' : 'counter'}>
              {codePoints(normalized.title)} / {TITLE_MAX}
            </span>
          </div>
        </div>
        <div className="field">
          <label htmlFor="task-description">Описание</label>
          <textarea
            id="task-description"
            rows={6}
            value={description}
            readOnly={locked}
            aria-invalid={errors.description ? true : undefined}
            aria-describedby="task-description-count task-description-error"
            onChange={(e) => {
              setDescription(e.target.value);
              setLocalErrors((v) => ({ ...v, description: '' }));
            }}
          />
          <div className="field__meta">
            <span id="task-description-error" className="field__error">
              {errors.description}
            </span>
            <span
              id="task-description-count"
              className={codePoints(normalized.description) > DESCRIPTION_MAX ? 'counter counter--over' : 'counter'}
            >
              {codePoints(normalized.description)} / {DESCRIPTION_MAX}
            </span>
          </div>
        </div>

        <div aria-live="polite">
          {phase === 'unknown' && (
            <div className="callout callout--warning" role="alert">
              <h2>Результат отправки неизвестен</h2>
              <p>
                Ответ сервера не получен: задание могло быть уже создано. Повторите ту же отправку — она использует тот
                же ключ, и второе задание не появится. Поля заблокированы, пока исход неизвестен.
              </p>
              <p className="muted">{describeError(state.error)}</p>
              <div className="actions">
                <button type="button" className="btn btn--primary" onClick={() => void retrySame()}>
                  Повторить ту же отправку
                </button>
                <button type="button" className="btn btn--secondary" onClick={() => setConfirmDiscard(true)}>
                  Изменить данные…
                </button>
              </div>
            </div>
          )}
          {phase === 'failed' && (
            <p className="form-error" role="alert">
              Задание не создано: {describeError(state.error)}
            </p>
          )}
        </div>

        {phase !== 'unknown' && (
          <div className="actions">
            <button type="submit" className="btn btn--primary" aria-disabled={phase === 'sending' || undefined}>
              {phase === 'sending' ? 'Отправка…' : 'Создать задание'}
            </button>
          </div>
        )}
      </form>

      {confirmDiscard && (
        <Dialog title="Отказаться от восстановления?" onClose={() => setConfirmDiscard(false)}>
          <p>
            Предыдущая отправка могла уже создать задание. Если изменить данные, следующая отправка станет новым
            заданием с новым ключом. Сначала проверьте раздел «Мои задания».
          </p>
          <div className="actions">
            <button
              type="button"
              className="btn btn--danger"
              onClick={() => {
                discard();
                setConfirmDiscard(false);
              }}
            >
              Отказаться и изменить
            </button>
            <button type="button" className="btn btn--secondary" onClick={() => setConfirmDiscard(false)}>
              Отмена
            </button>
          </div>
        </Dialog>
      )}
    </section>
  );
}
