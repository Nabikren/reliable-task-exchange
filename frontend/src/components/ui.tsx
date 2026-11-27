import { useEffect, useRef, useState, type ReactNode, type Ref } from 'react';
import { formatDateTime, shortId } from '../format';
import { describeError } from '../i18n/errors';
import type { PagedList } from '../hooks/usePagedList';
import { BUSINESS_STATUS_LABELS, BUSINESS_STATUS_SHORT, knownCode, label } from '../i18n/labels';

export function DateTime({ value }: { value: string | null | undefined }) {
  if (!value) return <span className="muted">—</span>;
  return (
    <time dateTime={value} title={value}>
      {formatDateTime(value)}
    </time>
  );
}

/** Сокращённый UUID с полным значением в title и кнопкой копирования. */
export function CopyableId({ value, label: caption = 'идентификатор' }: { value: string; label?: string }) {
  const [copied, setCopied] = useState(false);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(value);
      setCopied(true);
      setTimeout(() => setCopied(false), 1500);
    } catch {
      setCopied(false);
    }
  };
  return (
    <span className="copy-id">
      <code title={value} data-full={value}>
        {shortId(value)}
      </code>
      <button type="button" className="btn btn--ghost btn--xs" onClick={() => void copy()} aria-label={`Скопировать ${caption} ${value}`}>
        {copied ? 'Скопировано' : 'Копировать'}
      </button>
    </span>
  );
}

const BUSINESS_TONE: Record<string, { tone: string; icon: string }> = {
  COMPLETED: { tone: 'success', icon: '✓' },
  ACTION_REQUIRED: { tone: 'danger', icon: '!' },
  CLOSED_WITHOUT_RESULT: { tone: 'warning', icon: '–' },
  IN_PROGRESS: { tone: 'info', icon: '◷' },
};

/**
 * Бизнес-статус: значок + текст (не только цвет). Зелёная отметка — только при COMPLETED и подтверждённом
 * исполнении; несогласованная пара показывается нейтрально.
 */
export function BusinessStatusBadge({
  status,
  executionConfirmed,
  short = false,
}: {
  status: string;
  executionConfirmed: boolean;
  short?: boolean;
}) {
  const completed = status === 'COMPLETED' && executionConfirmed;
  const known = knownCode(BUSINESS_STATUS_LABELS, status);
  const style = completed ? BUSINESS_TONE.COMPLETED : status === 'COMPLETED' ? undefined : BUSINESS_TONE[status];
  const tone = known && style ? style.tone : 'neutral';
  const icon = known && style ? style.icon : '?';
  const text =
    status === 'COMPLETED' && !executionConfirmed
      ? 'Статус не подтверждён'
      : label(short ? BUSINESS_STATUS_SHORT : BUSINESS_STATUS_LABELS, status);
  return (
    <span className={`badge badge--${tone}`} data-status={status}>
      <span className="badge__icon" aria-hidden="true">
        {icon}
      </span>
      {text}
    </span>
  );
}

export function Badge({ tone = 'neutral', children }: { tone?: string; children: ReactNode }) {
  return <span className={`badge badge--${tone}`}>{children}</span>;
}

export function LoadingState({ text = 'Загрузка…' }: { text?: string }) {
  return (
    <p className="state state--loading" role="status">
      <span className="spinner" aria-hidden="true" />
      {text}
    </p>
  );
}

/**
 * Ошибка загрузки с «Повторить». Кнопка остаётся в DOM и активной во время повтора (aria-busy), поэтому фокус не
 * теряется при начале запроса. Если после успешного повтора блок ошибки исчезает вместе с кнопкой под фокусом,
 * фокус переходит на заголовок ближайшей секции/страницы, а не в BODY.
 */
export function ErrorState({ error, onRetry, title = 'Не удалось загрузить данные', busy = false }: {
  error: unknown;
  onRetry?: () => void;
  title?: string;
  busy?: boolean;
}) {
  const buttonRef = useRef<HTMLButtonElement>(null);
  /** Пользователь нажал «Повторить» этой кнопкой (значит, фокус был на ней). */
  const retried = useRef(false);
  useEffect(() => {
    const button = buttonRef.current;
    const scope = button?.closest('section, .page') ?? null;
    return () => {
      if (!retried.current || !scope?.isConnected) return;
      const active = document.activeElement;
      if (active !== null && active !== document.body) return;
      const heading = scope.querySelector<HTMLElement>('h1, h2');
      if (!heading) return;
      if (!heading.hasAttribute('tabindex')) heading.setAttribute('tabindex', '-1');
      heading.focus({ preventScroll: true });
    };
  }, []);
  return (
    <div className="state state--error" role="alert">
      <p>
        <strong>{title}.</strong> {describeError(error)}
      </p>
      {onRetry && (
        <BusyButton
          ref={buttonRef}
          className="btn btn--secondary btn--sm"
          busy={busy}
          busyText="Повтор…"
          onClick={() => {
            retried.current = document.activeElement === buttonRef.current;
            onRetry();
          }}
        >
          Повторить
        </BusyButton>
      )}
    </div>
  );
}

/**
 * Кнопка, которая на время запроса не становится нативно `disabled` (иначе браузер уводит фокус в BODY):
 * aria-disabled + aria-busy и защита от повторного нажатия в обработчике.
 */
export function BusyButton({
  busy,
  busyText,
  onClick,
  children,
  className,
  ref,
}: {
  busy: boolean;
  busyText: string;
  onClick: () => void;
  children: ReactNode;
  className: string;
  ref?: Ref<HTMLButtonElement>;
}) {
  return (
    <button
      type="button"
      ref={ref}
      className={className}
      aria-disabled={busy || undefined}
      aria-busy={busy || undefined}
      onClick={() => {
        if (!busy) onClick();
      }}
    >
      {busy ? busyText : children}
    </button>
  );
}

export function EmptyState({ children }: { children: ReactNode }) {
  return <div className="state state--empty">{children}</div>;
}

/**
 * Состояние загрузки списка с пагинацией: первая загрузка, переход на другую страницу и ошибка перехода.
 * Строки на экране всегда принадлежат странице из подписи пагинатора; запрошенная страница названа отдельно.
 */
export function PagedState<T>({ list }: { list: PagedList<T> }) {
  const { state, target, switching, switchFailed, reload, refreshing, stay } = list;
  const shown = state.data ? state.data.page + 1 : null;
  return (
    <>
      {state.status === 'loading' && <LoadingState />}
      {switching && <LoadingState text={`Загружается страница ${target + 1}…`} />}
      {state.status === 'error' && !switchFailed && <ErrorState error={state.error} onRetry={reload} busy={refreshing} />}
      {switchFailed && (
        <div className="state state--error" role="alert">
          <p>
            <strong>Страница {target + 1} не загрузилась.</strong> {describeError(state.error)} Ниже по-прежнему
            страница {shown}.
          </p>
          <div className="actions">
            <BusyButton className="btn btn--secondary btn--sm" busy={refreshing} busyText="Повтор…" onClick={reload}>
              Повторить загрузку страницы {target + 1}
            </BusyButton>
            <button type="button" className="btn btn--ghost btn--sm" onClick={stay}>
              Остаться на странице {shown}
            </button>
          </div>
        </div>
      )}
    </>
  );
}

/** Пагинатор: подпись — из принятого ответа; переходы считаются от запрошенной страницы (быстрые клики не теряются). */
export function Pagination<T>({ list }: { list: PagedList<T> }) {
  const data = list.state.data;
  if (!data || data.totalPages <= 1) return null;
  const { target, goTo } = list;
  const first = target <= 0;
  const last = target + 1 >= data.totalPages;
  return (
    <nav className="pagination" aria-label="Страницы">
      <button
        type="button"
        className="btn btn--secondary btn--sm"
        aria-disabled={first || undefined}
        onClick={() => !first && goTo(target - 1)}
      >
        ← Назад
      </button>
      <span data-shown-page={data.page + 1}>
        Страница {data.page + 1} из {data.totalPages}
      </span>
      <button
        type="button"
        className="btn btn--secondary btn--sm"
        aria-disabled={last || undefined}
        onClick={() => !last && goTo(target + 1)}
      >
        Вперёд →
      </button>
    </nav>
  );
}

export function PageHeader({ title, children, id = 'page-title' }: { title: string; children?: ReactNode; id?: string }) {
  return (
    <div className="page-header">
      <h1 id={id} tabIndex={-1}>
        {title}
      </h1>
      {children && <div className="page-header__actions">{children}</div>}
    </div>
  );
}

export function RefreshButton({ onClick, busy, className = 'btn btn--secondary btn--sm' }: {
  onClick: () => void;
  busy: boolean;
  className?: string;
}) {
  return (
    <BusyButton className={className} busy={busy} busyText="Обновление…" onClick={onClick}>
      Обновить
    </BusyButton>
  );
}

/** Список «термин — значение» для карточек. */
export function Facts({ items }: { items: ReadonlyArray<[string, ReactNode]> }) {
  return (
    <dl className="facts">
      {items.map(([term, value]) => (
        <div className="facts__row" key={term}>
          <dt>{term}</dt>
          <dd>{value}</dd>
        </div>
      ))}
    </dl>
  );
}
