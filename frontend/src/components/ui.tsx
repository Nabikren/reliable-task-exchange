import { useState, type ReactNode } from 'react';
import { formatDateTime, shortId } from '../format';
import { describeError } from '../i18n/errors';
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

export function ErrorState({ error, onRetry, title = 'Не удалось загрузить данные' }: {
  error: unknown;
  onRetry?: () => void;
  title?: string;
}) {
  return (
    <div className="state state--error" role="alert">
      <p>
        <strong>{title}.</strong> {describeError(error)}
      </p>
      {onRetry && (
        <button type="button" className="btn btn--secondary btn--sm" onClick={onRetry}>
          Повторить
        </button>
      )}
    </div>
  );
}

export function EmptyState({ children }: { children: ReactNode }) {
  return <div className="state state--empty">{children}</div>;
}

export function Pagination({
  page,
  totalPages,
  onPage,
}: {
  page: number;
  totalPages: number;
  onPage: (page: number) => void;
}) {
  if (totalPages <= 1) return null;
  return (
    <nav className="pagination" aria-label="Страницы">
      <button type="button" className="btn btn--secondary btn--sm" disabled={page <= 0} onClick={() => onPage(page - 1)}>
        ← Назад
      </button>
      <span>
        Страница {page + 1} из {totalPages}
      </span>
      <button
        type="button"
        className="btn btn--secondary btn--sm"
        disabled={page + 1 >= totalPages}
        onClick={() => onPage(page + 1)}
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

export function RefreshButton({ onClick, busy }: { onClick: () => void; busy: boolean }) {
  return (
    <button type="button" className="btn btn--secondary btn--sm" onClick={onClick} disabled={busy}>
      {busy ? 'Обновление…' : 'Обновить'}
    </button>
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
