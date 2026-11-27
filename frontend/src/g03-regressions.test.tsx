import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { useRef, useState } from 'react';
import { Dialog } from './components/Dialog';
import { HealthIndicator, healthAnnouncement } from './components/HealthIndicator';
import { fakeBackend, initiatorTask, json, login, page, renderAs, T1, type RecordedCall, type Reply } from './test/fakeBackend';

/**
 * Регрессии G03 (C07): наблюдаемое поведение — подписи, строки, фокус, маршруты, live-region и запросы.
 */

function deferred() {
  let resolve: (r: Reply) => void = () => {};
  const promise = new Promise<Reply>((r) => {
    resolve = r;
  });
  return { promise, resolve };
}

const LIST = 'GET /backend/api/initiator/tasks';
const pageOf = (call: RecordedCall) => Number(new URL(call.url, 'http://x').searchParams.get('page') ?? '0');
const ids = (p: number) => Array.from({ length: 20 }, (_, i) => `00000000-0000-4000-8000-${String(p * 20 + i).padStart(12, '0')}`);
function listPage(p: number, totalItems = 60) {
  return json(200, {
    items: ids(p).map((taskId, i) => initiatorTask({ taskId, title: `Задание ${p * 20 + i + 1}` })),
    page: p,
    size: 20,
    totalItems,
    totalPages: Math.ceil(totalItems / 20),
  });
}
const shownIds = () => Array.from(document.querySelectorAll('[data-task-id]')).map((el) => el.getAttribute('data-task-id'));
const caption = () => screen.getByRole('navigation', { name: 'Страницы' }).querySelector('span')?.textContent;

describe('G03-P3-001: атомарная пагинация', () => {
  it('во время задержки подпись, строки и totals остаются от страницы 1; target назван отдельно', async () => {
    const slow = deferred();
    fakeBackend({ [LIST]: (call) => (pageOf(call) === 1 ? slow.promise : listPage(pageOf(call))) });
    const user = await renderAs('initiator', '#/tasks');
    await screen.findByRole('link', { name: 'Задание 1' });
    await user.click(screen.getByRole('button', { name: 'Вперёд →' }));

    expect(await screen.findByText('Загружается страница 2…')).toBeInTheDocument();
    expect(caption()).toBe('Страница 1 из 3');
    expect(shownIds()).toEqual(ids(0));

    await act(async () => slow.resolve(listPage(1)));
    await waitFor(() => expect(caption()).toBe('Страница 2 из 3'));
    expect(shownIds()).toEqual(ids(1));
    expect(shownIds().filter((id) => ids(0).includes(id as string))).toEqual([]);
    expect(screen.queryByText('Загружается страница 2…')).not.toBeInTheDocument();
  });

  it('ошибка перехода не оставляет строки страницы 1 под подписью 2; повтор запрашивает именно страницу 2', async () => {
    let fail = true;
    const backend = fakeBackend({ [LIST]: (call) => (pageOf(call) === 1 && fail ? 'network-error' : listPage(pageOf(call))) });
    const user = await renderAs('initiator', '#/tasks');
    await screen.findByRole('link', { name: 'Задание 1' });
    await user.click(screen.getByRole('button', { name: 'Вперёд →' }));

    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Страница 2 не загрузилась');
    expect(alert).toHaveTextContent('Ниже по-прежнему страница 1');
    expect(caption()).toBe('Страница 1 из 3');
    expect(shownIds()).toEqual(ids(0));

    fail = false;
    const before = backend.apiCalls('GET', '/backend/api/initiator/tasks').length;
    await user.click(within(alert).getByRole('button', { name: 'Повторить загрузку страницы 2' }));
    await waitFor(() => expect(caption()).toBe('Страница 2 из 3'));
    expect(shownIds()).toEqual(ids(1));
    const retried = backend.apiCalls('GET', '/backend/api/initiator/tasks').slice(before);
    expect(retried.map(pageOf)).toEqual([1]);
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
  });

  it('«Остаться на странице 1» честно откатывает выбор', async () => {
    fakeBackend({ [LIST]: (call) => (pageOf(call) === 1 ? 'network-error' : listPage(pageOf(call))) });
    const user = await renderAs('initiator', '#/tasks');
    await screen.findByRole('link', { name: 'Задание 1' });
    await user.click(screen.getByRole('button', { name: 'Вперёд →' }));
    await user.click(await screen.findByRole('button', { name: 'Остаться на странице 1' }));
    await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument());
    expect(caption()).toBe('Страница 1 из 3');
    expect(shownIds()).toEqual(ids(0));
  });

  it('быстрый переход 1→2→3: поздний ответ страницы 2 не перезаписывает страницу 3', async () => {
    const slow2 = deferred();
    fakeBackend({ [LIST]: (call) => (pageOf(call) === 1 ? slow2.promise : listPage(pageOf(call))) });
    const user = await renderAs('initiator', '#/tasks');
    await screen.findByRole('link', { name: 'Задание 1' });
    await user.click(screen.getByRole('button', { name: 'Вперёд →' }));
    await user.click(screen.getByRole('button', { name: 'Вперёд →' }));
    await waitFor(() => expect(caption()).toBe('Страница 3 из 3'));
    expect(shownIds()).toEqual(ids(2));

    await act(async () => slow2.resolve(listPage(1)));
    await new Promise((r) => setTimeout(r, 20));
    expect(caption()).toBe('Страница 3 из 3');
    expect(shownIds()).toEqual(ids(2));
  });
});

describe('G03-P3-002: явный выход сбрасывает маршрут', () => {
  it('после выхода инициатора с карточки оператор попадает в свою очередь, а не на «Раздел недоступен»', async () => {
    fakeBackend({
      [`GET /backend/api/initiator/tasks/${T1}`]: () => json(200, initiatorTask()),
      'GET /backend/api/operator/incidents': () => json(200, page([])),
    });
    const user = await renderAs('initiator', `#/tasks/${T1}`);
    await screen.findByRole('heading', { name: 'Сверить реестр', level: 1 });
    await user.click(screen.getByRole('button', { name: 'Выйти' }));
    expect(window.location.hash === '' || window.location.hash === '#/').toBe(true);

    await login('operator');
    expect(await screen.findByRole('heading', { name: 'Очередь проблем', level: 1 })).toBeInTheDocument();
    expect(screen.queryByText('Раздел недоступен')).not.toBeInTheDocument();
    expect(window.location.hash).toBe('#/operator/incidents');
  });

  it('«Назад» на адрес прошлого пользователя после выхода не мешает: новый вход — на стартовый раздел роли', async () => {
    fakeBackend({
      [`GET /backend/api/initiator/tasks/${T1}`]: () => json(200, initiatorTask()),
      'GET /backend/api/operator/incidents': () => json(200, page([])),
    });
    const user = await renderAs('initiator', `#/tasks/${T1}`);
    await screen.findByRole('heading', { name: 'Сверить реестр', level: 1 });
    await user.click(screen.getByRole('button', { name: 'Выйти' }));
    // Имитация «Назад»: адресная строка снова показывает маршрут прошлого пользователя, данных нет без входа.
    act(() => {
      window.location.hash = `#/tasks/${T1}`;
    });
    expect(screen.getByRole('heading', { name: 'Вход' })).toBeInTheDocument();
    await login('operator');
    expect(await screen.findByRole('heading', { name: 'Очередь проблем', level: 1 })).toBeInTheDocument();
  });

  it('после истечения сеанса (401) повторный вход возвращает на тот же адрес', async () => {
    let expired = false;
    fakeBackend({
      [`GET /backend/api/initiator/tasks/${T1}`]: () => (expired ? new Response(null, { status: 401 }) : json(200, initiatorTask())),
    });
    const user = await renderAs('initiator', `#/tasks/${T1}`);
    await screen.findByRole('heading', { name: 'Сверить реестр', level: 1 });
    expired = true;
    await user.click(screen.getByRole('button', { name: 'Обновить' }));
    expect(await screen.findByText(/Сеанс завершён/)).toBeInTheDocument();
    expired = false;
    await login('initiator');
    expect(await screen.findByRole('heading', { name: 'Сверить реестр', level: 1 })).toBeInTheDocument();
    expect(window.location.hash).toBe(`#/tasks/${T1}`);
  });
});

describe('G03-P3-003: фокус не уходит в BODY', () => {
  it('«Обновить»: во время запроса и после успеха фокус остаётся на кнопке', async () => {
    let gate: ReturnType<typeof deferred> | null = null;
    fakeBackend({ [LIST]: () => (gate ? gate.promise : json(200, page([initiatorTask()]))) });
    const user = await renderAs('initiator', '#/tasks');
    await screen.findByRole('link', { name: 'Сверить реестр' });
    const refresh = screen.getByRole('button', { name: 'Обновить' });
    gate = deferred();
    await user.click(refresh);
    expect(refresh).toHaveFocus();
    expect(refresh).toHaveAttribute('aria-busy', 'true');
    expect(refresh).toHaveAttribute('aria-disabled', 'true');
    expect(refresh).not.toBeDisabled();
    await act(async () => gate?.resolve(json(200, page([initiatorTask()]))));
    await waitFor(() => expect(refresh).not.toHaveAttribute('aria-busy'));
    expect(refresh).toHaveFocus();
    expect(document.activeElement).not.toBe(document.body);
  });

  it('«Обновить» с ошибкой: фокус остаётся на кнопке, ошибка объявлена', async () => {
    let fail = false;
    fakeBackend({ [LIST]: () => (fail ? 'network-error' : json(200, page([initiatorTask()]))) });
    const user = await renderAs('initiator', '#/tasks');
    await screen.findByRole('link', { name: 'Сверить реестр' });
    const refresh = screen.getByRole('button', { name: 'Обновить' });
    fail = true;
    await user.click(refresh);
    expect(await screen.findByRole('alert')).toHaveTextContent('Нет связи с сервером');
    expect(refresh).toHaveFocus();
  });

  it('«Повторить» после ошибки: при успехе фокус переходит на заголовок страницы, а не в BODY', async () => {
    let fail = true;
    fakeBackend({ [LIST]: () => (fail ? 'network-error' : json(200, page([initiatorTask()]))) });
    const user = await renderAs('initiator', '#/tasks');
    const retry = within(await screen.findByRole('alert')).getByRole('button', { name: 'Повторить' });
    fail = false;
    retry.focus();
    await user.click(retry);
    await screen.findByRole('link', { name: 'Сверить реестр' });
    await waitFor(() => expect(screen.getByRole('heading', { name: 'Мои задания', level: 1 })).toHaveFocus());
  });

  it('после создания задания фокус на заголовке результата', async () => {
    fakeBackend({
      'POST /backend/api/initiator/tasks': (call) =>
        json(201, { replayed: false, task: initiatorTask({ title: (call.body as { title: string }).title }) }),
    });
    const user = await renderAs('initiator', '#/tasks/new');
    await screen.findByRole('heading', { name: 'Новое задание' });
    await user.type(screen.getByLabelText('Название'), 'Отчёт');
    await user.type(screen.getByLabelText('Описание'), 'Сформировать');
    await user.click(screen.getByRole('button', { name: 'Создать задание' }));
    const heading = await screen.findByRole('heading', { name: 'Задание создано' });
    await waitFor(() => expect(heading).toHaveFocus());
    await user.click(screen.getByRole('button', { name: 'Создать ещё одно' }));
    await waitFor(() => expect(screen.getByLabelText('Название')).toHaveFocus());
  });
});

describe('G03-P3-004: health без речевого шума', () => {
  it('healthAnnouncement: тот же статус и первая успешная проверка не объявляются', () => {
    expect(healthAnnouncement('Сервис', 'UP', 'UP')).toBeNull();
    expect(healthAnnouncement('Сервис', 'UNREACHABLE', 'UNREACHABLE')).toBeNull();
    expect(healthAnnouncement('Сервис', 'CHECKING', 'UP')).toBeNull();
    expect(healthAnnouncement('Сервис', 'UP', 'CHECKING')).toBeNull();
    expect(healthAnnouncement('Сервис', 'UP', 'DOWN')).toBe('Сервис: неисправен.');
    expect(healthAnnouncement('Сервис', 'CHECKING', 'UNREACHABLE')).toBe('Сервис: нет связи.');
    expect(healthAnnouncement('Сервис', 'DOWN', 'UP')).toBe('Сервис: снова работает.');
  });

  function Harness() {
    const [state, setState] = useState<'CHECKING' | 'UP' | 'UNREACHABLE'>('CHECKING');
    const [checkedAt, setCheckedAt] = useState<string | null>(null);
    const n = useRef(0);
    return (
      <>
        <HealthIndicator title="Внутренний сервис" state={state} checkedAt={checkedAt} />
        <button type="button" onClick={() => setCheckedAt(new Date(Date.UTC(2026, 10, 28, 10, 0, n.current++)).toISOString())}>
          poll
        </button>
        <button type="button" onClick={() => setState('UP')}>up</button>
        <button type="button" onClick={() => setState('UNREACHABLE')}>down</button>
      </>
    );
  }

  it('время проверки не находится в live-region; объявляется только смена состояния, по одному разу', async () => {
    const user = userEvent.setup();
    render(<Harness />);
    const indicator = document.querySelector('.health') as HTMLElement;
    expect(indicator).not.toHaveAttribute('role');
    expect(indicator).not.toHaveAttribute('aria-live');
    const live = within(indicator).getByRole('status');
    const mutations: string[] = [];
    const observer = new MutationObserver(() => mutations.push(live.textContent ?? ''));
    observer.observe(live, { subtree: true, childList: true, characterData: true });

    await user.click(screen.getByText('up'));
    for (let i = 0; i < 4; i++) await user.click(screen.getByText('poll'));
    expect(indicator).toHaveTextContent(/проверено в/);
    expect(live).not.toHaveTextContent(/проверено/);
    expect(live).toHaveTextContent('');
    expect(mutations).toEqual([]); // первая проверка «работает» и четыре poll — ни одного объявления

    await user.click(screen.getByText('down'));
    for (let i = 0; i < 3; i++) await user.click(screen.getByText('poll'));
    await user.click(screen.getByText('down'));
    expect(live).toHaveTextContent('Внутренний сервис: нет связи.');

    await user.click(screen.getByText('up'));
    await user.click(screen.getByText('poll'));
    expect(live).toHaveTextContent('Внутренний сервис: снова работает.');
    observer.disconnect();
    expect(new Set(mutations)).toEqual(new Set(['Внутренний сервис: нет связи.', 'Внутренний сервис: снова работает.']));
  });
});

describe('G03-P2-001: Dialog с явной политикой начального фокуса', () => {
  function Harness({ initial }: { initial: 'default' | 'cancel' }) {
    const [open, setOpen] = useState(false);
    const [confirmed, setConfirmed] = useState(0);
    const cancel = useRef<HTMLButtonElement>(null);
    return (
      <>
        <button type="button" onClick={() => setOpen(true)}>Открыть</button>
        <output>{confirmed}</output>
        {open && (
          <Dialog title="Опасно?" onClose={() => setOpen(false)} {...(initial === 'cancel' ? { initialFocus: cancel } : {})}>
            <button type="button" onClick={() => setConfirmed((c) => c + 1)}>Подтвердить</button>
            <button type="button" ref={cancel} onClick={() => setOpen(false)}>Отмена</button>
          </Dialog>
        )}
      </>
    );
  }

  it('по умолчанию фокус на заголовке: два Enter ничего не подтверждают', async () => {
    const user = userEvent.setup();
    render(<Harness initial="default" />);
    screen.getByRole('button', { name: 'Открыть' }).focus();
    await user.keyboard('{Enter}');
    expect(screen.getByRole('heading', { name: 'Опасно?' })).toHaveFocus();
    await user.keyboard('{Enter}');
    expect(screen.getByRole('status')).toHaveTextContent('0');
    await user.tab();
    expect(screen.getByRole('button', { name: 'Подтвердить' })).toHaveFocus();
    await user.tab();
    expect(screen.getByRole('button', { name: 'Отмена' })).toHaveFocus();
    await user.tab();
    expect(screen.getByRole('button', { name: 'Подтвердить' })).toHaveFocus();
    await user.tab({ shift: true });
    expect(screen.getByRole('button', { name: 'Отмена' })).toHaveFocus();
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Открыть' })).toHaveFocus();
  });

  it('ref-политика ставит фокус на «Отмена» независимо от порядка кнопок', async () => {
    const user = userEvent.setup();
    render(<Harness initial="cancel" />);
    screen.getByRole('button', { name: 'Открыть' }).focus();
    await user.keyboard('{Enter}');
    expect(screen.getByRole('button', { name: 'Отмена' })).toHaveFocus();
    await user.keyboard('{Enter}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(screen.getByRole('status')).toHaveTextContent('0');
  });
});
