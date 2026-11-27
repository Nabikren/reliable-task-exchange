import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError } from '../api/client';

export type AsyncState<T> =
  | { status: 'loading'; data: undefined; error: undefined }
  | { status: 'success'; data: T; error: undefined }
  | { status: 'error'; data: T | undefined; error: unknown };

export interface AsyncResult<T> {
  state: AsyncState<T>;
  /** Повторная загрузка; данные прошлой загрузки остаются видимыми до ответа. */
  reload: () => void;
  refreshing: boolean;
}

/**
 * Загрузка с защитой от устаревших ответов: каждый запуск получает свой AbortController, ответ принимается только
 * от последнего запуска и только пока компонент смонтирован.
 */
export function useAsync<T>(loader: (signal: AbortSignal) => Promise<T>, deps: readonly unknown[]): AsyncResult<T> {
  const [state, setState] = useState<AsyncState<T>>({ status: 'loading', data: undefined, error: undefined });
  const [refreshing, setRefreshing] = useState(false);
  const [tick, setTick] = useState(0);
  const loaderRef = useRef(loader);
  loaderRef.current = loader;

  useEffect(() => {
    const controller = new AbortController();
    setRefreshing(true);
    loaderRef.current(controller.signal).then(
      (data) => {
        if (controller.signal.aborted) return;
        setState({ status: 'success', data, error: undefined });
        setRefreshing(false);
      },
      (error: unknown) => {
        if (controller.signal.aborted) return;
        if (error instanceof ApiError && error.kind === 'aborted') return;
        setState((prev) => ({ status: 'error', data: prev.data, error }));
        setRefreshing(false);
      },
    );
    return () => controller.abort();
  }, [...deps, tick]);

  const reload = useCallback(() => setTick((t) => t + 1), []);
  return { state, reload, refreshing };
}
