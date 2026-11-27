import { useCallback, useRef, useState } from 'react';
import type { PageView } from '../api/types';
import { useAsync, type AsyncResult } from './useAsync';

export interface PagedList<T> extends AsyncResult<PageView<T>> {
  /** Запрошенная страница (0-based). Может отличаться от `state.data.page`, пока ответ не принят. */
  target: number;
  /** Перейти на страницу; повторный выбор той же страницы после ошибки повторяет именно этот запрос. */
  goTo: (page: number) => void;
  /** Отказаться от перехода и вернуться к странице, которая сейчас показана. */
  stay: () => void;
  /** Идёт загрузка другой страницы, чем показанная. */
  switching: boolean;
  /** Последняя загрузка запрошенной страницы завершилась ошибкой, а на экране осталась другая страница. */
  switchFailed: boolean;
}

/**
 * Пагинация с атомарной публикацией: номер страницы, строки и totals на экране берутся из одного принятого ответа
 * (`state.data`), а запрошенная страница (`target`) показывается отдельно. Устаревшие ответы отбрасывает useAsync:
 * каждый новый запрос отменяет предыдущий и принимается только последний.
 */
export function usePagedList<T>(
  loader: (page: number, signal: AbortSignal) => Promise<PageView<T>>,
  deps: readonly unknown[],
): PagedList<T> {
  const [target, setTarget] = useState(0);
  const result = useAsync((signal) => loader(target, signal), [...deps, target]);
  const { state, reload, refreshing } = result;
  const shown = state.data?.page;
  const targetRef = useRef(target);
  targetRef.current = target;

  const goTo = useCallback(
    (page: number) => {
      if (page < 0) return;
      if (page === targetRef.current) reload();
      else setTarget(page);
    },
    [reload],
  );
  const stay = useCallback(() => {
    if (shown !== undefined) setTarget(shown);
  }, [shown]);

  const differs = shown !== undefined && shown !== target;
  return {
    ...result,
    target,
    goTo,
    stay,
    switching: differs && refreshing,
    switchFailed: differs && state.status === 'error',
  };
}
