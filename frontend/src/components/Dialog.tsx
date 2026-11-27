import { useEffect, useId, useRef, type ReactNode, type RefObject } from 'react';

/**
 * Куда ставить фокус при открытии:
 * - `'title'` — на заголовок диалога (без действия; безопасно для необратимых операций);
 * - ref — на конкретный контрол (например, «Отмена»);
 * - `'first'` — на первый фокусируемый элемент (только для неопасных диалогов).
 * Политика задаётся явно и не зависит от порядка кнопок в DOM.
 */
export type DialogInitialFocus = 'title' | 'first' | RefObject<HTMLElement | null>;

const FOCUSABLE =
  'button:not([disabled]), textarea:not([disabled]), input:not([disabled]), select, a[href], [tabindex]:not([tabindex="-1"])';

/**
 * Модальный диалог: удерживает фокус внутри, закрывается Escape, возвращает фокус элементу, который его открыл.
 * По умолчанию начальный фокус — на заголовке: открывающий Enter и случайный повторный Enter ничего не подтверждают.
 */
export function Dialog({
  title,
  onClose,
  children,
  initialFocus = 'title',
  describedBy,
}: {
  title: string;
  onClose: () => void;
  children: ReactNode;
  initialFocus?: DialogInitialFocus;
  describedBy?: string;
}) {
  const titleId = useId();
  const ref = useRef<HTMLDivElement>(null);
  const titleRef = useRef<HTMLHeadingElement>(null);
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;
  const initialFocusRef = useRef(initialFocus);

  useEffect(() => {
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const node = ref.current;
    const focusables = () => (node ? Array.from(node.querySelectorAll<HTMLElement>(FOCUSABLE)) : []);
    const policy = initialFocusRef.current;
    const target =
      policy === 'title' ? titleRef.current : policy === 'first' ? (focusables()[0] ?? null) : policy.current;
    (target ?? titleRef.current ?? node)?.focus();

    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault();
        onCloseRef.current();
        return;
      }
      if (event.key !== 'Tab') return;
      const list = focusables();
      if (list.length === 0) return;
      const first = list[0] as HTMLElement;
      const last = list[list.length - 1] as HTMLElement;
      const active = document.activeElement;
      const outside = !(active instanceof Node) || !node?.contains(active) || !list.includes(active as HTMLElement);
      // С заголовка (он вне цикла Tab) — к первому/последнему контролу; дальше — замкнутый цикл.
      if (event.shiftKey && (active === first || outside)) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && (active === last || outside)) {
        event.preventDefault();
        first.focus();
      }
    };
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('keydown', onKey);
      opener?.focus();
    };
  }, []);

  return (
    <div className="dialog-backdrop">
      <div
        className="dialog"
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        aria-describedby={describedBy}
        ref={ref}
        tabIndex={-1}
      >
        <h2 id={titleId} className="dialog__title" tabIndex={-1} ref={titleRef}>
          {title}
        </h2>
        {children}
      </div>
    </div>
  );
}
