import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { App } from '../App';
import { basicAuthorization } from '../api/client';

/**
 * Поддельный транспорт для component-тестов: отвечает по маршрутам «METHOD /path» (без query) и записывает каждый
 * запрос. Проверяются видимое поведение и фактические запросы, а не внутренности компонентов.
 */
export interface RecordedCall {
  method: string;
  path: string;
  url: string;
  headers: Headers;
  body: unknown;
}

export type Reply = Response | 'network-error';
export type Handler = (call: RecordedCall) => Reply | Promise<Reply>;

export function json(status: number, body: unknown, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': status >= 400 ? 'application/problem+json' : 'application/json', ...headers },
  });
}

export function problem(status: number, code: string, extra: Record<string, unknown> = {}): Response {
  return json(status, { status, code, detail: `${code} detail`, ...extra });
}

export function page<T>(items: T[], totalItems = items.length) {
  return { items, page: 0, size: 20, totalItems, totalPages: Math.max(1, Math.ceil(totalItems / 20)) };
}

export const ACCOUNTS = {
  initiator: { password: 'initiator-demo', roles: ['INITIATOR'] },
  operator: { password: 'operator-demo', roles: ['OPERATOR'] },
} as const;

export function fakeBackend(routes: Record<string, Handler> = {}) {
  const calls: RecordedCall[] = [];
  const validAuth = new Map(
    Object.entries(ACCOUNTS).map(([u, a]) => [basicAuthorization(u, a.password), { username: u, roles: [...a.roles] }]),
  );
  const fetchMock = vi.fn(async (input: string, init: RequestInit = {}) => {
    const url = String(input);
    const path = url.split('?')[0] ?? url;
    const method = init.method ?? 'GET';
    const headers = new Headers(init.headers);
    const call: RecordedCall = {
      method,
      path,
      url,
      headers,
      body: typeof init.body === 'string' ? (JSON.parse(init.body) as unknown) : undefined,
    };
    calls.push(call);
    if (path.endsWith('/api/health')) return json(200, { status: 'UP', checkedAt: null });
    const handler = routes[`${method} ${path}`];
    if (path === '/backend/api/me' && !handler) {
      const user = validAuth.get(headers.get('Authorization') ?? '');
      return user ? json(200, user) : new Response(null, { status: 401 });
    }
    if (!handler) return problem(404, 'NOT_FOUND');
    const reply = await handler(call);
    if (reply === 'network-error') throw new TypeError('Failed to fetch');
    return reply;
  });
  vi.stubGlobal('fetch', fetchMock);
  const apiCalls = (method: string, path: string) => calls.filter((c) => c.method === method && c.path === path);
  return { calls, apiCalls, fetchMock };
}

export async function login(username: keyof typeof ACCOUNTS | string, password?: string) {
  const user = userEvent.setup();
  await user.type(screen.getByLabelText('Логин'), username);
  await user.type(
    screen.getByLabelText('Пароль'),
    password ?? (username in ACCOUNTS ? ACCOUNTS[username as keyof typeof ACCOUNTS].password : 'x'),
  );
  await user.click(screen.getByRole('button', { name: 'Войти' }));
  return user;
}

export async function renderAs(username: keyof typeof ACCOUNTS, hash: string) {
  window.location.hash = hash;
  render(<App config={{ backendBaseUrl: '/backend', emulatorBaseUrl: '/emulator' }} />);
  return login(username);
}

export const T1 = '11111111-1111-4111-8111-111111111111';
export const BK1 = '22222222-2222-4222-8222-222222222222';

export function initiatorTask(overrides: Record<string, unknown> = {}) {
  return {
    taskId: T1,
    title: 'Сверить реестр',
    description: 'Описание',
    status: 'PENDING_DELIVERY',
    businessStatus: 'IN_PROGRESS',
    executionConfirmed: false,
    confirmedAt: null,
    resultSummary: null,
    createdAt: '2026-11-27T10:00:00Z',
    updatedAt: '2026-11-27T10:00:00Z',
    ...overrides,
  };
}
