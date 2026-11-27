import { act, renderHook, waitFor } from '@testing-library/react';
import { useIdempotentAction } from '../hooks/useIdempotentAction';
import { ApiClient, ApiError } from './client';

/**
 * Регрессия R10-P2-001: deadline клиента покрывает не только заголовки, но и полное чтение тела. Ответы —
 * настоящие `Response` с `ReadableStream`: заголовки приходят сразу, тело может зависнуть, оборваться или закончиться.
 */
const encoder = new TextEncoder();
const DEADLINE_MS = 40;
/** Предел ожидания в тесте: если deadline обходится, тест падает по этому сроку, а не висит. */
const TEST_LIMIT_MS = 1000;

function streamResponse(
  status: number,
  chunks: string[],
  end: 'never' | { closeAfterMs: number } | { errorAfterMs: number },
  contentType = 'application/json',
): Response {
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(encoder.encode(chunk));
      if (end === 'never') return;
      if ('closeAfterMs' in end) setTimeout(() => controller.close(), end.closeAfterMs);
      else setTimeout(() => controller.error(new TypeError('connection reset')), end.errorAfterMs);
    },
  });
  return new Response(body, { status, headers: { 'Content-Type': contentType } });
}

function client(onUnauthorized = vi.fn()) {
  return new ApiClient({
    baseUrl: '/backend',
    getAuthorization: () => 'Basic dGVzdDp0ZXN0',
    onUnauthorized,
    defaultTimeoutMs: DEADLINE_MS,
  });
}

/** Исход запроса или 'hung', если он не завершился за предел теста. */
async function settle<T>(promise: Promise<T>): Promise<T | ApiError | 'hung'> {
  const hung = new Promise<'hung'>((resolve) => setTimeout(() => resolve('hung'), TEST_LIMIT_MS));
  return Promise.race([promise.catch((e: unknown) => e as ApiError), hung]);
}

describe('ApiClient: общий deadline до конца тела ответа', () => {
  it('1. 200 с заголовками сразу и незавершённым JSON-телом → timeout в пределах deadline', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(streamResponse(200, ['{"items":['], 'never')));
    const started = Date.now();
    const outcome = await settle(client().request('/api/initiator/tasks'));
    expect(outcome).toBeInstanceOf(ApiError);
    expect((outcome as ApiError).kind).toBe('timeout');
    expect((outcome as ApiError).status).toBe(200);
    expect(Date.now() - started).toBeLessThan(TEST_LIMIT_MS / 2);
  });

  it('2. зависшее тело ответа на POST → outcomeUnknown; повтор идёт тем же ключом и payload', async () => {
    const replay = () =>
      new Response(JSON.stringify({ replayed: true, task: { taskId: 't-1' } }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(streamResponse(201, ['{"replayed":false,"task":{'], 'never'))
      .mockResolvedValueOnce(replay());
    vi.stubGlobal('fetch', fetchMock);
    const api = client();
    const send = async (key: string, payload: { title: string }) =>
      (await api.request<{ replayed: boolean }>('/api/initiator/tasks', {
        method: 'POST',
        headers: { 'Idempotency-Key': key },
        body: payload,
      })).data;
    const { result } = renderHook(() => useIdempotentAction(send, (a, b) => a.title === b.title));

    let first: Awaited<ReturnType<typeof result.current.submit>> | undefined;
    await act(async () => {
      first = await result.current.submit({ title: 'Отчёт' });
    });
    expect(first).toMatchObject({ phase: 'unknown' });
    const error = (first as { error: unknown }).error as ApiError;
    expect(error.kind).toBe('timeout');
    expect(error.outcomeUnknown).toBe(true);
    expect(result.current.state.phase).toBe('unknown');

    await act(async () => {
      await result.current.retrySame();
    });
    expect(result.current.state.phase).toBe('succeeded');
    const [a, b] = fetchMock.mock.calls as Array<[string, RequestInit]>;
    const key = (init: RequestInit) => new Headers(init.headers).get('Idempotency-Key');
    expect(key(b![1])).toBe(key(a![1]));
    expect(b![1].body).toBe(a![1].body);
  });

  it('3. тело завершается до deadline → JSON прочитан, поздней отмены нет', async () => {
    const fetchMock = vi.fn().mockResolvedValue(streamResponse(200, ['{"username":"op",', '"roles":[]}'], { closeAfterMs: 10 }));
    vi.stubGlobal('fetch', fetchMock);
    const response = await client().request<{ username: string }>('/api/me', { timeoutMs: 200 });
    expect(response.data.username).toBe('op');
    const signal = (fetchMock.mock.calls[0] as [string, RequestInit])[1].signal as AbortSignal;
    await new Promise((r) => setTimeout(r, 260));
    expect(signal.aborted).toBe(false);
  });

  it('4. внешний сигнал прерывает зависшее тело → aborted, не timeout', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(streamResponse(200, ['{"items":'], 'never')));
    const external = new AbortController();
    const pending = settle(client().request('/api/initiator/tasks', { signal: external.signal, timeoutMs: 5000 }));
    setTimeout(() => external.abort(), 20);
    const outcome = await pending;
    expect((outcome as ApiError).kind).toBe('aborted');
  });

  it('5. обрыв тела без deadline → network', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(streamResponse(200, ['{"ite'], { errorAfterMs: 5 })));
    const outcome = await settle(client().request('/api/initiator/tasks', { timeoutMs: 5000 }));
    expect((outcome as ApiError).kind).toBe('network');
    expect((outcome as ApiError).outcomeUnknown).toBe(true);
  });

  it('6. штатный 409 problem+json до deadline остаётся http с code и detail', async () => {
    vi.stubGlobal(
      'fetch',
      vi
        .fn()
        .mockResolvedValue(
          streamResponse(409, ['{"status":409,"code":"DELIVERY_ALREADY_ACCEPTED",', '"detail":"Delivery accepted"}'], { closeAfterMs: 5 }, 'application/problem+json'),
        ),
    );
    const outcome = await settle(client().request('/api/operator/tasks/x/retry', { method: 'POST', body: { reason: 'r' }, timeoutMs: 500 }));
    expect(outcome).toBeInstanceOf(ApiError);
    expect(outcome).toMatchObject({ kind: 'http', status: 409, code: 'DELIVERY_ALREADY_ACCEPTED', detail: 'Delivery accepted' });
    expect((outcome as ApiError).outcomeUnknown).toBe(false);
  });

  it('зависшие заголовки тоже ограничены deadline', async () => {
    vi.stubGlobal('fetch', vi.fn(() => new Promise<Response>(() => undefined)));
    const outcome = await settle(client().request('/api/me'));
    expect((outcome as ApiError).kind).toBe('timeout');
  });
});

describe('health: ограниченный обмен', () => {
  it('7. зависшее тело health → UNREACHABLE в пределах deadline, следующий опрос выполняется', async () => {
    const { useServiceHealth } = await import('../useServiceHealth');
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(streamResponse(200, ['{"status":"U'], 'never'))
      .mockImplementation(() => Promise.resolve(new Response(JSON.stringify({ status: 'UP', checkedAt: null }), { status: 200 })));
    vi.stubGlobal('fetch', fetchMock);
    const { result } = renderHook(() => useServiceHealth('/backend', 30, DEADLINE_MS));
    await waitFor(() => expect(result.current.state).toBe('UNREACHABLE'), { timeout: TEST_LIMIT_MS });
    await waitFor(() => expect(result.current.state).toBe('UP'), { timeout: TEST_LIMIT_MS });
    expect(fetchMock.mock.calls.length).toBeGreaterThanOrEqual(2);
  });

  it('8. размонтирование отменяет текущий опрос и не планирует новый', async () => {
    const { useServiceHealth } = await import('../useServiceHealth');
    const fetchMock = vi.fn().mockResolvedValue(streamResponse(200, ['{"status":'], 'never'));
    vi.stubGlobal('fetch', fetchMock);
    const consoleError = vi.spyOn(console, 'error');
    const { result, unmount } = renderHook(() => useServiceHealth('/backend', 20, 5000));
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1));
    const signal = (fetchMock.mock.calls[0] as [string, RequestInit])[1].signal as AbortSignal;
    unmount();
    expect(signal.aborted).toBe(true);
    await new Promise((r) => setTimeout(r, 120));
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(result.current.state).toBe('CHECKING');
    expect(consoleError).not.toHaveBeenCalled();
  });
});
