import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { App } from './App';
import { fakeBackend, initiatorTask, json, login, page, problem, renderAs } from './test/fakeBackend';

const config = { backendBaseUrl: '/backend', emulatorBaseUrl: '/emulator' };

function noStoredCredentials() {
  expect(window.localStorage.length).toBe(0);
  expect(window.sessionStorage.length).toBe(0);
  expect(document.cookie).toBe('');
  expect(window.location.href).not.toMatch(/demo|Basic/);
}

describe('вход и роли', () => {
  beforeEach(() => {
    window.location.hash = '';
    window.localStorage.clear();
    window.sessionStorage.clear();
  });

  it('показывает экран входа и публичный health без входа', async () => {
    const backend = fakeBackend();
    render(<App config={config} />);
    expect(screen.getByRole('heading', { name: 'Вход' })).toBeInTheDocument();
    const indicator = await waitFor(() => {
      const el = document.querySelector('.health[data-health-state="UP"]');
      if (!el) throw new Error('health ещё не UP');
      return el;
    });
    expect(indicator).toHaveTextContent('Внутренний сервисРаботает');
    expect(screen.queryByRole('navigation', { name: 'Основная навигация' })).not.toBeInTheDocument();
    const health = backend.calls.filter((c) => c.path.endsWith('/api/health'));
    expect(health.length).toBeGreaterThan(0);
    expect(health.every((c) => !c.headers.has('Authorization'))).toBe(true);
  });

  it('неверные учётные данные — русская ошибка, сессии нет', async () => {
    fakeBackend();
    render(<App config={config} />);
    await login('initiator', 'wrong-password');
    expect(await screen.findByRole('alert')).toHaveTextContent('Неверный логин или пароль.');
    expect(screen.getByLabelText('Пароль')).toHaveValue('');
    expect(screen.queryByRole('button', { name: 'Выйти' })).not.toBeInTheDocument();
    noStoredCredentials();
  });

  it('инициатор видит только свою навигацию; роль берётся из ответа /api/me', async () => {
    const backend = fakeBackend({ 'GET /backend/api/initiator/tasks': () => json(200, page([initiatorTask()])) });
    await renderAs('initiator', '');
    const nav = await screen.findByRole('navigation', { name: 'Основная навигация' });
    expect(within(nav).getAllByRole('link').map((a) => a.textContent)).toEqual([
      'Мои задания',
      'Создать задание',
      'Отчёт выполненных',
    ]);
    expect(await screen.findByRole('heading', { name: 'Мои задания' })).toBeInTheDocument();
    expect(screen.queryByText('Очередь проблем')).not.toBeInTheDocument();
    expect(screen.getByText('Инициатор')).toBeInTheDocument();
    const me = backend.apiCalls('GET', '/backend/api/me')[0];
    expect(me?.headers.get('Authorization')).toMatch(/^Basic /);
    noStoredCredentials();
  });

  it('оператор видит очередь проблем и не видит создание и отчёт инициатора', async () => {
    // Ответ очереди удерживается барьером: сначала виден «Загрузка…», empty state — только после ответа API.
    let releaseIncidents!: () => void;
    const incidentsReleased = new Promise<void>((resolve) => {
      releaseIncidents = resolve;
    });
    const backend = fakeBackend({
      'GET /backend/api/operator/incidents': async () => {
        await incidentsReleased;
        return json(200, page([]));
      },
    });
    await renderAs('operator', '');
    const nav = await screen.findByRole('navigation', { name: 'Основная навигация' });
    expect(within(nav).getAllByRole('link').map((a) => a.textContent)).toEqual([
      'Очередь проблем',
      'Все задания',
      'Журнал результатов',
    ]);
    expect(await screen.findByRole('heading', { name: 'Очередь проблем' })).toBeInTheDocument();
    await waitFor(() => expect(backend.apiCalls('GET', '/backend/api/operator/incidents')).toHaveLength(1));
    expect(screen.getByText('Загрузка…')).toBeInTheDocument();
    expect(screen.queryByText('Открытых проблем нет.')).not.toBeInTheDocument();
    releaseIncidents();
    expect(await screen.findByText('Открытых проблем нет.')).toBeInTheDocument();
    expect(screen.queryByText('Загрузка…')).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Создать задание' })).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Отчёт выполненных' })).not.toBeInTheDocument();
  });

  it('инициатор по прямой ссылке на раздел оператора видит отказ, запроса к API оператора нет', async () => {
    const backend = fakeBackend();
    await renderAs('initiator', '#/operator/incidents');
    expect(await screen.findByRole('heading', { name: 'Раздел недоступен' })).toBeInTheDocument();
    expect(backend.calls.some((c) => c.path.startsWith('/backend/api/operator'))).toBe(false);
  });

  it('выход очищает сессию; следующий запрос требует нового входа', async () => {
    const backend = fakeBackend({ 'GET /backend/api/initiator/tasks': () => json(200, page([])) });
    const user = await renderAs('initiator', '#/tasks');
    await screen.findByText('У вас пока нет заданий.');
    await user.click(screen.getByRole('button', { name: 'Выйти' }));
    expect(screen.getByRole('heading', { name: 'Вход' })).toBeInTheDocument();
    expect(screen.getByText(/Вы вышли из системы/)).toBeInTheDocument();
    expect(screen.getByLabelText('Логин')).toHaveValue('');
    expect(screen.getByLabelText('Пароль')).toHaveValue('');
    const before = backend.calls.length;
    await new Promise((r) => setTimeout(r, 20));
    expect(backend.calls.slice(before).every((c) => !c.headers.has('Authorization'))).toBe(true);
    noStoredCredentials();
  });

  it('401 после входа завершает локальную сессию с понятным сообщением', async () => {
    let expired = false;
    fakeBackend({
      'GET /backend/api/initiator/tasks': () => (expired ? new Response(null, { status: 401 }) : json(200, page([]))),
    });
    const user = await renderAs('initiator', '#/tasks');
    await screen.findByText('У вас пока нет заданий.');
    expired = true;
    await user.click(screen.getByRole('button', { name: 'Обновить' }));
    expect(await screen.findByText(/Сеанс завершён/)).toBeInTheDocument();
    expect(screen.getByRole('heading', { name: 'Вход' })).toBeInTheDocument();
    noStoredCredentials();
  });

  it('403 показывается как отсутствие прав, а не как сетевая ошибка', async () => {
    fakeBackend({ 'GET /backend/api/initiator/tasks': () => problem(403, 'REQUEST_FAILED') });
    await renderAs('initiator', '#/tasks');
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Недостаточно прав для этого действия (403)');
    expect(alert).not.toHaveTextContent('Нет связи');
    expect(screen.getByRole('button', { name: 'Выйти' })).toBeInTheDocument();
  });

  it('сетевая ошибка чтения показывается отдельно и повторяется по кнопке', async () => {
    let fail = true;
    fakeBackend({
      'GET /backend/api/initiator/tasks': () => (fail ? 'network-error' : json(200, page([initiatorTask()]))),
    });
    const user = await renderAs('initiator', '#/tasks');
    expect(await screen.findByRole('alert')).toHaveTextContent('Нет связи с сервером');
    fail = false;
    await user.click(screen.getByRole('button', { name: 'Повторить' }));
    expect(await screen.findByRole('link', { name: 'Сверить реестр' })).toBeInTheDocument();
  });

  it('неизвестный бизнес-статус не ломает страницу', async () => {
    fakeBackend({
      'GET /backend/api/initiator/tasks': () => json(200, page([initiatorTask({ businessStatus: 'NEW_STATE' })])),
    });
    await renderAs('initiator', '#/tasks');
    expect(await screen.findByText('Неизвестное состояние (NEW_STATE)')).toBeInTheDocument();
  });

  it('нет роли интерфейса — вход отклонён', async () => {
    fakeBackend({ 'GET /backend/api/me': () => json(200, { username: 'auditor', roles: ['AUDITOR'] }) });
    render(<App config={config} />);
    await login('auditor', 'pw');
    expect(await screen.findByRole('alert')).toHaveTextContent('нет роли инициатора или оператора');
  });

  it('прямая ссылка сохраняется после входа', async () => {
    fakeBackend({ 'GET /backend/api/initiator/reports/completed': () => json(200, page([])) });
    await renderAs('initiator', '#/report');
    expect(await screen.findByRole('heading', { name: 'Отчёт выполненных' })).toBeInTheDocument();
    await waitFor(() => expect(window.location.hash).toBe('#/report'));
  });

  it('демо-кнопки только заполняют поля', async () => {
    const backend = fakeBackend();
    render(<App config={config} />);
    await userEvent.click(screen.getByRole('button', { name: 'Заполнить: Оператор' }));
    expect(screen.getByLabelText('Логин')).toHaveValue('operator');
    expect(backend.apiCalls('GET', '/backend/api/me')).toHaveLength(0);
  });
});
