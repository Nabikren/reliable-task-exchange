import { useCallback, useRef, useState } from 'react';
import { ApiError } from '../api/client';
import { newIdempotencyKey } from '../uuid';

/**
 * Одно пользовательское намерение = один Idempotency-Key до окончательного исхода.
 *
 * - `sending`: повторный клик игнорируется (синхронный ref, не только disabled-кнопка);
 * - `unknown`: ответ не получен — key и нормализованный payload сохраняются, «Повторить ту же отправку»
 *   использует их же; другой payload требует явного `discard()`;
 * - `succeeded` / `failed`: исход окончательный, следующее намерение получит новый key.
 */
export type IntentPhase = 'idle' | 'sending' | 'unknown' | 'succeeded' | 'failed';

export interface IntentState<P, R> {
  phase: IntentPhase;
  payload: P | null;
  result: R | null;
  error: unknown;
}

export type SubmitOutcome<R> =
  | 'busy'
  | 'needs-discard'
  | { phase: 'succeeded' | 'unknown' | 'failed'; error: unknown; result: R | null };

export function useIdempotentAction<P, R>(
  send: (key: string, payload: P) => Promise<R>,
  equals: (a: P, b: P) => boolean,
) {
  const [state, setState] = useState<IntentState<P, R>>({ phase: 'idle', payload: null, result: null, error: null });
  const pending = useRef<{ key: string; payload: P } | null>(null);
  const busy = useRef(false);
  const sendRef = useRef(send);
  sendRef.current = send;

  const submit = useCallback(
    async (payload: P): Promise<SubmitOutcome<R>> => {
      if (busy.current) return 'busy';
      const previous = pending.current;
      if (previous && !equals(previous.payload, payload)) return 'needs-discard';
      const intent = previous ?? { key: newIdempotencyKey(), payload };
      pending.current = intent;
      busy.current = true;
      setState({ phase: 'sending', payload: intent.payload, result: null, error: null });
      try {
        const result = await sendRef.current(intent.key, intent.payload);
        pending.current = null;
        setState({ phase: 'succeeded', payload: intent.payload, result, error: null });
        return { phase: 'succeeded', error: null, result };
      } catch (error) {
        const unknown = error instanceof ApiError && error.outcomeUnknown;
        if (!unknown) pending.current = null;
        const phase = unknown ? 'unknown' : 'failed';
        setState({ phase, payload: intent.payload, result: null, error });
        return { phase, error, result: null };
      } finally {
        busy.current = false;
      }
    },
    [equals],
  );

  const retrySame = useCallback(async (): Promise<SubmitOutcome<R>> => {
    if (!pending.current) return 'busy';
    return submit(pending.current.payload);
  }, [submit]);

  /** Явный отказ от восстановления неизвестного исхода. */
  const discard = useCallback(() => {
    if (busy.current) return;
    pending.current = null;
    setState({ phase: 'idle', payload: null, result: null, error: null });
  }, []);

  return { state, submit, retrySame, discard };
}
