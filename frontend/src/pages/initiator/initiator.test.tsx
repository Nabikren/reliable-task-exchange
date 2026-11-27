import { screen, waitFor, within } from '@testing-library/react';
import { fakeBackend, initiatorTask, json, page, problem, renderAs, T1, type RecordedCall } from '../../test/fakeBackend';

const CREATE = 'POST /backend/api/initiator/tasks';
const created = (call: RecordedCall, status = 201) =>
  json(status, { replayed: status === 200, task: initiatorTask({ title: (call.body as { title: string }).title }) });

async function openForm() {
  const user = await renderAs('initiator', '#/tasks/new');
  await screen.findByRole('heading', { name: 'Новое задание' });
  return user;
}

describe('создание задания и идемпотентность намерения', () => {
  it('двойной клик отправляет один POST', async () => {
    let release: () => void = () => {};
    const backend = fakeBackend({
      [CREATE]: (call) =>
        new Promise((resolve) => {
          release = () => resolve(created(call));
        }),
    });
    const user = await openForm();
    await user.type(screen.getByLabelText('Название'), 'Отчёт');
    await user.type(screen.getByLabelText('Описание'), 'Сформировать');
    const button = screen.getByRole('button', { name: 'Создать задание' });
    await user.dblClick(button);
    await user.click(button);
    expect(backend.apiCalls('POST', '/backend/api/initiator/tasks')).toHaveLength(1);
    release();
    expect(await screen.findByRole('heading', { name: 'Задание создано' })).toBeInTheDocument();
    expect(backend.apiCalls('POST', '/backend/api/initiator/tasks')).toHaveLength(1);
  });

  it('неизвестный исход: форма сохраняется, повтор использует тот же key и payload, ответ 200 — безопасный повтор', async () => {
    let first = true;
    const backend = fakeBackend({
      [CREATE]: (call) => {
        if (first) {
          first = false;
          return 'network-error';
        }
        return created(call, 200);
      },
    });
    const user = await openForm();
    await user.type(screen.getByLabelText('Название'), '  Отчёт за ноябрь ');
    await user.type(screen.getByLabelText('Описание'), 'Строка 1');
    await user.click(screen.getByRole('button', { name: 'Создать задание' }));

    expect(await screen.findByRole('heading', { name: 'Результат отправки неизвестен' })).toBeInTheDocument();
    expect(screen.getByLabelText('Название')).toHaveValue('  Отчёт за ноябрь ');
    expect(screen.getByLabelText('Название')).toHaveAttribute('readonly');
    await user.click(screen.getByRole('button', { name: 'Повторить ту же отправку' }));

    expect(await screen.findByRole('heading', { name: 'Задание уже было создано' })).toBeInTheDocument();
    expect(screen.getByText(/второе задание не создано/)).toBeInTheDocument();
    const posts = backend.apiCalls('POST', '/backend/api/initiator/tasks');
    expect(posts).toHaveLength(2);
    const [a, b] = posts as [RecordedCall, RecordedCall];
    expect(a.headers.get('Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/);
    expect(b.headers.get('Idempotency-Key')).toBe(a.headers.get('Idempotency-Key'));
    expect(a.body).toEqual({ title: 'Отчёт за ноябрь', description: 'Строка 1' });
    expect(b.body).toEqual(a.body);
  });

  it('502 от прокси тоже считается неизвестным исходом', async () => {
    fakeBackend({ [CREATE]: () => new Response('<html>Bad Gateway</html>', { status: 502 }) });
    const user = await openForm();
    await user.type(screen.getByLabelText('Название'), 'A');
    await user.type(screen.getByLabelText('Описание'), 'B');
    await user.click(screen.getByRole('button', { name: 'Создать задание' }));
    expect(await screen.findByRole('heading', { name: 'Результат отправки неизвестен' })).toBeInTheDocument();
  });

  it('изменение данных после неизвестного исхода требует явного отказа и даёт новый key', async () => {
    let first = true;
    const backend = fakeBackend({
      [CREATE]: (call) => {
        if (first) {
          first = false;
          return 'network-error';
        }
        return created(call);
      },
    });
    const user = await openForm();
    await user.type(screen.getByLabelText('Название'), 'Первое');
    await user.type(screen.getByLabelText('Описание'), 'Описание');
    await user.click(screen.getByRole('button', { name: 'Создать задание' }));
    await screen.findByRole('heading', { name: 'Результат отправки неизвестен' });

    await user.click(screen.getByRole('button', { name: 'Изменить данные…' }));
    const dialog = screen.getByRole('dialog', { name: 'Отказаться от восстановления?' });
    expect(within(dialog).getByText(/могла уже создать задание/)).toBeInTheDocument();
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(screen.getByLabelText('Название')).toHaveAttribute('readonly');

    await user.click(screen.getByRole('button', { name: 'Изменить данные…' }));
    await user.click(screen.getByRole('button', { name: 'Отказаться и изменить' }));
    expect(screen.getByLabelText('Название')).not.toHaveAttribute('readonly');
    await user.clear(screen.getByLabelText('Название'));
    await user.type(screen.getByLabelText('Название'), 'Второе');
    await user.click(screen.getByRole('button', { name: 'Создать задание' }));
    expect(await screen.findByRole('heading', { name: 'Задание создано' })).toBeInTheDocument();

    const [a, b] = backend.apiCalls('POST', '/backend/api/initiator/tasks') as [RecordedCall, RecordedCall];
    expect(b.headers.get('Idempotency-Key')).not.toBe(a.headers.get('Idempotency-Key'));
    expect(b.body).toEqual({ title: 'Второе', description: 'Описание' });
  });

  it('после успеха новое намерение получает новый key', async () => {
    const backend = fakeBackend({ [CREATE]: (call) => created(call) });
    const user = await openForm();
    for (const title of ['Раз', 'Раз']) {
      await user.type(screen.getByLabelText('Название'), title);
      await user.type(screen.getByLabelText('Описание'), 'Одно и то же');
      await user.click(screen.getByRole('button', { name: 'Создать задание' }));
      await screen.findByRole('heading', { name: 'Задание создано' });
      await user.click(screen.getByRole('button', { name: 'Создать ещё одно' }));
    }
    const keys = backend.apiCalls('POST', '/backend/api/initiator/tasks').map((c) => c.headers.get('Idempotency-Key'));
    expect(keys).toHaveLength(2);
    expect(keys[0]).not.toBe(keys[1]);
  });

  it('валидация на клиенте не отправляет запрос; ошибки сервера по полям показываются по-русски', async () => {
    const backend = fakeBackend({
      [CREATE]: () => problem(400, 'VALIDATION_FAILED', { errors: [{ field: 'title', code: 'INVALID_CHARACTERS' }] }),
    });
    const user = await openForm();
    await user.click(screen.getByRole('button', { name: 'Создать задание' }));
    expect(screen.getByText('Укажите название')).toBeInTheDocument();
    expect(screen.getByText('Опишите задание')).toBeInTheDocument();
    expect(backend.apiCalls('POST', '/backend/api/initiator/tasks')).toHaveLength(0);

    await user.type(screen.getByLabelText('Название'), 'Т');
    await user.type(screen.getByLabelText('Описание'), 'О');
    expect(screen.getByText('1 / 200')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Создать задание' }));
    expect(await screen.findByText('Недопустимые символы')).toBeInTheDocument();
    expect(screen.getByRole('alert')).toHaveTextContent('Задание не создано: Проверьте заполнение полей (400)');
    expect(screen.queryByText('Результат отправки неизвестен')).not.toBeInTheDocument();
  });
});

describe('статусы инициатора', () => {
  const detail = (task: Record<string, unknown>) => ({ [`GET /backend/api/initiator/tasks/${T1}`]: () => json(200, task) });

  it('DELIVERY_ACCEPTED — «В работе», а не «Выполнено»', async () => {
    fakeBackend(detail(initiatorTask({ status: 'DELIVERY_ACCEPTED' })));
    await renderAs('initiator', `#/tasks/${T1}`);
    expect(await screen.findByRole('heading', { name: 'В работе' })).toBeInTheDocument();
    expect(screen.getByText('Принято внешней системой, ожидается результат.')).toBeInTheDocument();
    expect(screen.queryByText('Выполнено')).not.toBeInTheDocument();
    expect(document.querySelector('.badge--success')).toBeNull();
  });

  it('COMPLETED с подтверждением — «Выполнено», зелёная отметка, время и результат', async () => {
    fakeBackend(
      detail(
        initiatorTask({
          businessStatus: 'COMPLETED',
          executionConfirmed: true,
          status: 'DELIVERY_ACCEPTED',
          confirmedAt: '2026-11-27T10:05:00Z',
          resultSummary: 'Реестр сверен',
        }),
      ),
    );
    await renderAs('initiator', `#/tasks/${T1}`);
    expect(await screen.findByRole('heading', { name: 'Выполнено' })).toBeInTheDocument();
    expect(screen.getByText('Реестр сверен')).toBeInTheDocument();
    expect(document.querySelector('.badge--success')).toHaveTextContent('Выполнено');
    expect(document.querySelector('time[datetime="2026-11-27T10:05:00Z"]')).not.toBeNull();
  });

  it('CLOSED_WITHOUT_RESULT не получает семантики успеха', async () => {
    fakeBackend(detail(initiatorTask({ businessStatus: 'CLOSED_WITHOUT_RESULT', status: 'DELIVERY_PROBLEM' })));
    await renderAs('initiator', `#/tasks/${T1}`);
    expect(await screen.findByRole('heading', { name: 'Проблема закрыта без подтверждения результата' })).toBeInTheDocument();
    expect(screen.getByText(/не попадает в отчёт выполненных/)).toBeInTheDocument();
    expect(document.querySelector('.badge--success')).toBeNull();
    expect(screen.queryByText('Выполнено')).not.toBeInTheDocument();
  });

  it('ACTION_REQUIRED объясняется без технических деталей', async () => {
    fakeBackend(detail(initiatorTask({ businessStatus: 'ACTION_REQUIRED', status: 'DELIVERY_PROBLEM' })));
    await renderAs('initiator', `#/tasks/${T1}`);
    expect(await screen.findByRole('heading', { name: 'Возникла проблема' })).toBeInTheDocument();
    expect(screen.getByText(/Её разбирает оператор/)).toBeInTheDocument();
    expect(document.body.textContent).not.toMatch(/HTTP_|lease|PARKED|422/);
  });

  it('COMPLETED без подтверждения не показывается успехом', async () => {
    fakeBackend(detail(initiatorTask({ businessStatus: 'COMPLETED', executionConfirmed: false })));
    await renderAs('initiator', `#/tasks/${T1}`);
    expect(await screen.findByText('Статус не подтверждён')).toBeInTheDocument();
    expect(document.querySelector('.badge--success')).toBeNull();
  });

  it('отчёт выполненных объясняет, что в нём только подтверждённое', async () => {
    fakeBackend({
      'GET /backend/api/initiator/reports/completed': () =>
        json(200, page([{ taskId: T1, title: 'Готово', confirmedAt: '2026-11-27T10:05:00Z', resultSummary: 'ОК', createdAt: '2026-11-27T10:00:00Z' }])),
    });
    await renderAs('initiator', '#/report');
    expect(await screen.findByRole('link', { name: 'Готово' })).toBeInTheDocument();
    expect(screen.getByText(/только задания, исполнение которых подтвердила внешняя система/)).toBeInTheDocument();
  });

  it('загрузка показывает индикатор до ответа', async () => {
    let release: () => void = () => {};
    fakeBackend({
      'GET /backend/api/initiator/tasks': () =>
        new Promise((resolve) => {
          release = () => resolve(json(200, page([])));
        }),
    });
    await renderAs('initiator', '#/tasks');
    expect(await screen.findByText('Загрузка…')).toBeInTheDocument();
    release();
    await waitFor(() => expect(screen.getByText('У вас пока нет заданий.')).toBeInTheDocument());
  });
});
