import { fetchHealth } from './health';

function jsonResponse(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

describe('fetchHealth', () => {
  it('UP при 200 и status=UP', async () => {
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse(200, { status: 'UP', checkedAt: '2026-01-01T00:00:00Z' }));
    vi.stubGlobal('fetch', fetchMock);
    await expect(fetchHealth('/backend')).resolves.toEqual({ state: 'UP', checkedAt: '2026-01-01T00:00:00Z' });
    expect(fetchMock).toHaveBeenCalledWith('/backend/api/health', expect.anything());
  });

  it('DOWN при 503', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(jsonResponse(503, { status: 'DOWN', checkedAt: null })));
    await expect(fetchHealth('/emulator')).resolves.toEqual({ state: 'DOWN', checkedAt: null });
  });

  it('UNREACHABLE при сетевой ошибке', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')));
    await expect(fetchHealth('/backend')).resolves.toEqual({ state: 'UNREACHABLE', checkedAt: null });
  });

  it('UNREACHABLE при не-JSON ответе прокси 502', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('<html>Bad Gateway</html>', { status: 502 })));
    await expect(fetchHealth('/backend')).resolves.toEqual({ state: 'UNREACHABLE', checkedAt: null });
  });
});

describe('fetchHealth: deadline полного обмена', () => {
  const stalled = () =>
    new Response(
      new ReadableStream<Uint8Array>({
        start(c) {
          c.enqueue(new TextEncoder().encode('{"status":"UP"'));
        },
      }),
      { status: 200, headers: { 'Content-Type': 'application/json' } },
    );

  it('зависшее тело → UNREACHABLE по собственному deadline', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(stalled()));
    const started = Date.now();
    await expect(fetchHealth('/backend', undefined, 40)).resolves.toEqual({ state: 'UNREACHABLE', checkedAt: null });
    expect(Date.now() - started).toBeLessThan(500);
  });

  it('внешняя отмена во время чтения тела → AbortError, а не результат', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(stalled()));
    const external = new AbortController();
    const pending = fetchHealth('/backend', external.signal, 5000);
    setTimeout(() => external.abort(), 20);
    await expect(pending).rejects.toMatchObject({ name: 'AbortError' });
  });
});
