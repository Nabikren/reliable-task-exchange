import { screen, waitFor, within } from '@testing-library/react';
import { BK1, fakeBackend, json, problem, renderAs, T1, type Handler, type RecordedCall } from '../../test/fakeBackend';

const base = `/backend/api/operator/tasks/${T1}`;

function operatorTask(overrides: Record<string, unknown> = {}) {
  return {
    taskId: T1,
    businessKey: BK1,
    initiator: { id: 1, username: 'initiator' },
    title: 'Проблемное задание',
    description: 'Описание',
    status: 'DELIVERY_PROBLEM',
    businessStatus: 'ACTION_REQUIRED',
    executionConfirmed: false,
    confirmedAt: null,
    latestIncidentState: 'OPEN',
    createdAt: '2026-11-27T10:00:00Z',
    updatedAt: '2026-11-27T10:01:00Z',
    ...overrides,
  };
}

const delivery = (status = 'PARKED') => ({
  outboxId: 1,
  messageType: 'TASK',
  schemaVersion: 1,
  status,
  availableAt: '2026-11-27T10:00:00Z',
  attemptCount: 1,
  lockedUntil: null,
  lastErrorCode: 'HTTP_422',
  lastErrorDetail: 'Content rejected',
  acknowledgedAt: null,
  createdAt: '2026-11-27T10:00:00Z',
  updatedAt: '2026-11-27T10:01:00Z',
});

const openIncident = {
  incidentId: 7,
  generation: 1,
  state: 'OPEN',
  openReason: 'DELIVERY_PARKED',
  openedAt: '2026-11-27T10:01:00Z',
  closedAt: null,
  closedBy: null,
  closeReason: null,
  closeCode: null,
};

function cardRoutes(overrides: Record<string, Handler> = {}): Record<string, Handler> {
  return {
    [`GET ${base}`]: () => json(200, { task: operatorTask(), delivery: delivery() }),
    [`GET ${base}/result`]: () =>
      json(200, {
        taskId: T1,
        businessKey: BK1,
        businessStatus: 'ACTION_REQUIRED',
        deliveryStatus: 'DELIVERY_PROBLEM',
        confirmedCompletion: { confirmed: false, messageId: null, arrivalSeq: null, confirmedAt: null },
        currentResult: null,
        latestReceipt: null,
        receipts: [],
        messages: [],
        incidents: [openIncident],
      }),
    [`GET ${base}/attempts`]: () =>
      json(200, {
        taskId: T1,
        businessKey: BK1,
        attempts: [
          {
            attemptId: '33333333-3333-4333-8333-333333333333',
            attemptNumber: 1,
            trigger: 'AUTOMATIC',
            outcome: 'PERMANENT_ERROR',
            workerId: 'w1',
            startedAt: '2026-11-27T10:00:30Z',
            finishedAt: '2026-11-27T10:00:31Z',
            httpStatus: 422,
            errorCode: 'HTTP_422',
            errorDetail: 'Content rejected',
          },
        ],
      }),
    [`GET ${base}/audit`]: () =>
      json(200, {
        taskId: T1,
        events: [
          {
            eventId: 1,
            eventType: 'TASK_CREATED',
            actor: { userId: 1, username: 'initiator', role: 'INITIATOR' },
            occurredAt: '2026-11-27T10:00:00Z',
            details: { title: 'Проблемное задание' },
          },
        ],
      }),
    [`GET ${base}/reconciliations`]: () => json(200, []),
    ...overrides,
  };
}

async function openCard(routes: Record<string, Handler>) {
  const backend = fakeBackend(routes);
  const user = await renderAs('operator', `#/operator/tasks/${T1}`);
  await screen.findByRole('heading', { name: 'Проблемное задание', level: 1 });
  await screen.findByText('Попытка 1');
  return { backend, user };
}

describe('карточка задания оператора', () => {
  it('показывает задание, попытки, инцидент и аудит человекочитаемо', async () => {
    await openCard(cardRoutes());
    // Краткое состояние и подробности показывают одно и то же состояние доставки.
    expect(screen.getAllByText('Остановлена, нужен оператор')).toHaveLength(2);
    expect(screen.getByText('Отказ внешней системы')).toBeInTheDocument();
    expect(document.querySelector('[data-incident-state="OPEN"]')).toHaveTextContent('Открыт');
    expect(screen.getByText('Задание создано')).toBeInTheDocument();
    expect(screen.getByText('Не подтверждено: внешняя система ещё не прислала корректный «завершено».')).toBeInTheDocument();
    expect(document.body.textContent).not.toMatch(/lease|leaseToken|Authorization/i);
  });

  it('ошибка одной секции не ломает остальные', async () => {
    fakeBackend(cardRoutes({ [`GET ${base}/audit`]: () => problem(500, 'INTERNAL_ERROR') }));
    await renderAs('operator', `#/operator/tasks/${T1}`);
    const audit = (await screen.findByRole('heading', { name: 'Журнал событий' })).closest('section') as HTMLElement;
    expect(await within(audit).findByRole('alert')).toHaveTextContent('Внутренняя ошибка сервера (500)');
    expect(await screen.findByText('Попытка 1')).toBeInTheDocument();
  });

  it('ручной повтор требует причину и объясняет, что это не выполнение; успех обновляет карточку', async () => {
    let retried = false;
    const { backend, user } = await openCard(
      cardRoutes({
        [`POST ${base}/retry`]: () => {
          retried = true;
          return json(202, { replayed: false, taskId: T1, previousStatus: 'PARKED', scheduledStatus: 'PENDING', scheduledAt: '2026-11-27T10:02:00Z' });
        },
        [`GET ${base}`]: () =>
          json(200, {
            task: operatorTask(retried ? { status: 'PENDING_DELIVERY' } : {}),
            delivery: delivery(retried ? 'PENDING' : 'PARKED'),
          }),
      }),
    );
    expect(screen.getByText(/не подтверждение\s+выполнения/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Запланировать повтор' }));
    expect(screen.getByText('Укажите причину')).toBeInTheDocument();
    expect(backend.apiCalls('POST', `${base}/retry`)).toHaveLength(0);

    const retryForm = screen.getByRole('form', { name: 'Ручной повтор доставки' });
    await user.type(within(retryForm).getByLabelText('Причина (обязательно)'), 'Партнёр исправил справочник');
    await user.click(screen.getByRole('button', { name: 'Запланировать повтор' }));
    expect(await screen.findByText(/Ручной повтор запланирован/, { selector: '.notice' })).toBeInTheDocument();
    const [call] = backend.apiCalls('POST', `${base}/retry`) as [RecordedCall];
    expect(call.body).toEqual({ reason: 'Партнёр исправил справочник' });
    expect(call.headers.get('Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/);
    await waitFor(() => expect(backend.apiCalls('GET', `${base}/attempts`).length).toBeGreaterThan(1));
  });

  it('конфликт 409 при повторе не показывает ложный успех и обновляет карточку', async () => {
    const { backend, user } = await openCard(
      cardRoutes({ [`POST ${base}/retry`]: () => problem(409, 'DELIVERY_ALREADY_ACCEPTED') }),
    );
    const retryForm = screen.getByRole('form', { name: 'Ручной повтор доставки' });
    await user.type(within(retryForm).getByLabelText('Причина (обязательно)'), 'Повтор');
    const before = backend.apiCalls('GET', base).length;
    await user.click(screen.getByRole('button', { name: 'Запланировать повтор' }));
    expect(await screen.findByText(/Внешняя система уже приняла доставку — повтор не нужен \(409\)/, { selector: '.notice' })).toBeInTheDocument();
    expect(screen.queryByText(/Ручной повтор запланирован/)).not.toBeInTheDocument();
    await waitFor(() => expect(backend.apiCalls('GET', base).length).toBeGreaterThan(before));
  });

  it('повтор с неизвестным исходом сохраняет тот же key', async () => {
    let first = true;
    const { backend, user } = await openCard(
      cardRoutes({
        [`POST ${base}/retry`]: () => {
          if (first) {
            first = false;
            return 'network-error';
          }
          return json(200, { replayed: true, taskId: T1, previousStatus: 'PARKED', scheduledStatus: 'PENDING', scheduledAt: '2026-11-27T10:02:00Z' });
        },
      }),
    );
    const retryForm = screen.getByRole('form', { name: 'Ручной повтор доставки' });
    await user.type(within(retryForm).getByLabelText('Причина (обязательно)'), 'Причина');
    await user.click(screen.getByRole('button', { name: 'Запланировать повтор' }));
    await user.click(await screen.findByRole('button', { name: 'Повторить то же действие' }));
    expect(await screen.findByText(/уже был запланирован ранее/, { selector: '.notice' })).toBeInTheDocument();
    const keys = backend.apiCalls('POST', `${base}/retry`).map((c) => c.headers.get('Idempotency-Key'));
    expect(keys).toHaveLength(2);
    expect(keys[1]).toBe(keys[0]);
  });

  it('закрытие без результата: причина, предупреждение в диалоге, явное подтверждение, без «Выполнено»', async () => {
    const { backend, user } = await openCard(
      cardRoutes({
        [`POST ${base}/resolve-without-result`]: () =>
          json(200, {
            replayed: false,
            taskId: T1,
            incidentId: 7,
            generation: 1,
            previousState: 'OPEN',
            newState: 'RESOLVED_WITHOUT_RESULT',
            resolvedAt: '2026-11-27T10:03:00Z',
            executionConfirmed: false,
          }),
      }),
    );
    const form = screen.getByRole('form', { name: 'Закрыть инцидент без результата' });
    await user.click(within(form).getByRole('button', { name: 'Закрыть без результата…' }));
    expect(within(form).getByText('Укажите причину')).toBeInTheDocument();
    await user.type(within(form).getByLabelText('Причина (обязательно)'), 'Партнёр отменил операцию');
    await user.click(within(form).getByRole('button', { name: 'Закрыть без результата…' }));

    const dialog = screen.getByRole('dialog', { name: 'Закрыть инцидент без результата?' });
    expect(within(dialog).getByText('Внешний результат не создаётся.')).toBeInTheDocument();
    expect(dialog).toHaveTextContent('в отчёт выполненных задание не попадёт');
    expect(backend.apiCalls('POST', `${base}/resolve-without-result`)).toHaveLength(0);
    await user.click(within(dialog).getByRole('button', { name: 'Подтверждаю: закрыть без результата' }));

    expect(await screen.findByText('Инцидент закрыт без результата. Исполнение не подтверждено.', { selector: '.notice' })).toBeInTheDocument();
    expect(screen.queryByText('Выполнено')).not.toBeInTheDocument();
    const [call] = backend.apiCalls('POST', `${base}/resolve-without-result`) as [RecordedCall];
    expect(call.body).toEqual({ reason: 'Партнёр отменил операцию' });
  });

  it('закрытие недоступно при подтверждённом исполнении', async () => {
    await openCard(
      cardRoutes({
        [`GET ${base}`]: () =>
          json(200, {
            task: operatorTask({ businessStatus: 'COMPLETED', executionConfirmed: true, confirmedAt: '2026-11-27T10:05:00Z', status: 'DELIVERY_ACCEPTED', latestIncidentState: 'AUTO_CLOSED' }),
            delivery: delivery('ACKNOWLEDGED'),
          }),
      }),
    );
    expect(screen.queryByRole('form', { name: 'Закрыть инцидент без результата' })).not.toBeInTheDocument();
    expect(screen.getByText(/Закрытие без результата недоступно: исполнение подтверждено/)).toBeInTheDocument();
    expect(screen.getByText(/Ручной повтор недоступен: исполнение уже подтверждено/)).toBeInTheDocument();
  });

  it('сверка показывает расхождения списком и подчёркивает, что ничего не исправляет', async () => {
    const run = {
      runId: '44444444-4444-4444-8444-444444444444',
      taskId: T1,
      businessKey: BK1,
      operator: 'operator',
      startedAt: '2026-11-27T10:04:00Z',
      finishedAt: '2026-11-27T10:04:01Z',
      status: 'DISCREPANCIES_FOUND',
      errorCode: null,
      externalHttpStatus: 200,
      discrepancies: [{ code: 'EXECUTED_BUT_NOT_CONFIRMED', detail: 'x' }, { code: 'BRAND_NEW_CODE' }],
      localSnapshot: { taskId: T1 },
      externalSnapshot: { state: 'EXECUTED' },
    };
    let done = false;
    const { user } = await openCard(
      cardRoutes({
        [`POST ${base}/reconciliations`]: () => {
          done = true;
          return json(201, run);
        },
        [`GET ${base}/reconciliations`]: () => json(200, done ? [run] : []),
      }),
    );
    expect(screen.getByText(/ничего не исправляет/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Сверить с внешней системой' }));
    expect(await screen.findByText('Сверка выполнена: Найдены расхождения. Ничего не исправлено.')).toBeInTheDocument();
    expect(await screen.findByText('Внешняя система исполнила операцию, подтверждение ещё не получено')).toBeInTheDocument();
    expect(screen.getByText('Неизвестное состояние (BRAND_NEW_CODE)')).toBeInTheDocument();
  });
});

describe('очередь и реестр оператора', () => {
  it('очередь проблем показывает инциденты со ссылкой на карточку', async () => {
    fakeBackend({
      'GET /backend/api/operator/incidents': () =>
        json(200, {
          items: [{ incidentId: 7, taskId: T1, businessKey: BK1, title: 'Отказ партнёра', generation: 1, openReason: 'DELIVERY_PARKED', openedAt: '2026-11-27T10:01:00Z', deliveryStatus: 'DELIVERY_PROBLEM' }],
          page: 0,
          size: 20,
          totalItems: 1,
          totalPages: 1,
        }),
    });
    await renderAs('operator', '#/operator/incidents');
    const link = await screen.findByRole('link', { name: 'Отказ партнёра' });
    expect(link).toHaveAttribute('href', `#/operator/tasks/${T1}`);
    expect(screen.getByText('Доставка остановлена после отказа')).toBeInTheDocument();
  });

  it('пустой журнал результатов', async () => {
    fakeBackend({
      'GET /backend/api/operator/result-receipts': () => json(200, { items: [], page: 0, size: 20, totalItems: 0, totalPages: 0 }),
    });
    await renderAs('operator', '#/operator/receipts');
    expect(await screen.findByText('Вызовов с результатами ещё не было.')).toBeInTheDocument();
  });
});

const RESOLVED = () =>
  json(200, {
    replayed: false,
    taskId: T1,
    incidentId: 7,
    generation: 1,
    previousState: 'OPEN',
    newState: 'RESOLVED_WITHOUT_RESULT',
    resolvedAt: '2026-11-27T10:03:00Z',
    executionConfirmed: false,
  });

describe('G03-P2-001: безопасное подтверждение закрытия без результата', () => {
  it('открывающий Enter и второй Enter не отправляют POST; фокус на «Отмена», затем возвращается на кнопку', async () => {
    const { backend, user } = await openCard(cardRoutes({ [`POST ${base}/resolve-without-result`]: RESOLVED }));
    const form = screen.getByRole('form', { name: 'Закрыть инцидент без результата' });
    await user.type(within(form).getByLabelText('Причина (обязательно)'), 'Нельзя исправить повтором');
    const opener = within(form).getByRole('button', { name: 'Закрыть без результата…' });
    opener.focus();
    await user.keyboard('{Enter}');
    const dialog = screen.getByRole('dialog', { name: 'Закрыть инцидент без результата?' });
    const confirm = within(dialog).getByRole('button', { name: 'Подтверждаю: закрыть без результата' });
    const cancel = within(dialog).getByRole('button', { name: 'Отмена' });
    expect(cancel).toHaveFocus();
    expect(confirm).not.toHaveFocus();
    expect(dialog).toHaveAccessibleDescription(/Внешний результат не создаётся/);

    await user.keyboard('{Enter}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(opener).toHaveFocus();
    expect(backend.apiCalls('POST', `${base}/resolve-without-result`)).toHaveLength(0);
    expect(document.querySelector('[data-incident-state="OPEN"]')).toBeInTheDocument();
  });

  it('Tab/Shift+Tab циклятся внутри, Escape закрывает, явное подтверждение с клавиатуры отправляет один POST', async () => {
    const { backend, user } = await openCard(cardRoutes({ [`POST ${base}/resolve-without-result`]: RESOLVED }));
    const form = screen.getByRole('form', { name: 'Закрыть инцидент без результата' });
    await user.type(within(form).getByLabelText('Причина (обязательно)'), 'Партнёр отменил');
    const opener = within(form).getByRole('button', { name: 'Закрыть без результата…' });
    await user.click(opener);
    let dialog = screen.getByRole('dialog');
    const confirm = () => within(screen.getByRole('dialog')).getByRole('button', { name: 'Подтверждаю: закрыть без результата' });
    const cancel = () => within(screen.getByRole('dialog')).getByRole('button', { name: 'Отмена' });
    await user.tab();
    expect(confirm()).toHaveFocus();
    await user.tab({ shift: true });
    expect(cancel()).toHaveFocus();
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(opener).toHaveFocus();
    expect(backend.apiCalls('POST', `${base}/resolve-without-result`)).toHaveLength(0);

    await user.keyboard('{Enter}');
    dialog = screen.getByRole('dialog');
    expect(dialog).toBeInTheDocument();
    await user.tab({ shift: true });
    expect(confirm()).toHaveFocus();
    await user.keyboard('{Enter}');
    expect(await screen.findByText('Инцидент закрыт без результата. Исполнение не подтверждено.', { selector: '.notice' })).toBeInTheDocument();
    expect(backend.apiCalls('POST', `${base}/resolve-without-result`)).toHaveLength(1);
  });
});

describe('G03-P3-006 / P3-003: карточка оператора', () => {
  it('единый бейдж «Нужен оператор»; инициаторская формулировка не используется', async () => {
    await openCard(cardRoutes());
    expect(screen.getAllByText('Нужен оператор').length).toBeGreaterThanOrEqual(1);
    expect(screen.queryByText('Возникла проблема, её разбирает оператор')).not.toBeInTheDocument();
  });

  it('порядок чтения: кратко → действия → подробности → попытки/журнал/сверки', async () => {
    await openCard(cardRoutes());
    const order = ['Кратко', 'Действия', 'Задание и доставка', 'Результат и инциденты', 'Попытки доставки', 'Журнал событий', 'История сверок'].map(
      (name) => screen.getByRole('heading', { name, level: 2 }),
    );
    for (let i = 1; i < order.length; i++) {
      expect(order[i - 1]!.compareDocumentPosition(order[i]!) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    }
    const summary = screen.getByRole('region', { name: 'Кратко' });
    expect(summary).toHaveTextContent('Открытый инцидент');
    expect(summary).not.toHaveTextContent('Открытый инцидентНет');
    expect(summary).toHaveTextContent('HTTP_422');
    expect(screen.getAllByRole('form', { name: 'Ручной повтор доставки' })).toHaveLength(1);
  });

  it('«Обновить» секции не теряет фокус ни при начале запроса, ни после ошибки', async () => {
    let failAttempts = false;
    const routes = cardRoutes();
    const okAttempts = routes[`GET ${base}/attempts`]!;
    const { user } = await openCard({
      ...routes,
      [`GET ${base}/attempts`]: (call) => (failAttempts ? 'network-error' : okAttempts(call)),
    });
    const section = screen.getByRole('region', { name: 'Попытки доставки' });
    const refresh = within(section).getByRole('button', { name: 'Обновить' });
    failAttempts = true;
    await user.click(refresh);
    expect(refresh).toHaveFocus();
    expect(await within(section).findByRole('alert')).toBeInTheDocument();
    expect(refresh).toHaveFocus();
    expect(document.activeElement).not.toBe(document.body);
  });
});
