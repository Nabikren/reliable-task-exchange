import { expect, test, type Browser, type Page } from '@playwright/test';
import {
  backendGet,
  createTaskViaApi,
  createTaskViaUi,
  executionCount,
  login,
  resetFaults,
  setFaultPlan,
  uniqueTitle,
  waitForQuietDelivery,
  waitForBusinessStatus,
} from './helpers';

/**
 * Сценарии C06 на настоящем стеке. Fault plan эмулятора сбрасывается перед каждым тестом; данные уникальны для
 * прогона (RUN-префикс), поэтому порядок и остатки прошлых запусков не влияют.
 */
test.beforeEach(async ({ request }) => {
  await resetFaults(request);
  await waitForQuietDelivery(request);
});

test.afterEach(async ({ request }) => {
  await waitForQuietDelivery(request);
  await resetFaults(request);
});

async function operatorPage(browser: Browser): Promise<Page> {
  const context = await browser.newContext();
  const page = await context.newPage();
  await login(page, 'operator');
  return page;
}

test('1. неверный вход и разделение навигации ролей', async ({ page }) => {
  await page.goto('/');
  await expect(page.getByRole('heading', { name: 'Вход' })).toBeVisible();
  await page.getByLabel('Логин').fill('initiator');
  await page.getByLabel('Пароль').fill('not-the-password');
  await page.getByRole('button', { name: 'Войти' }).click();
  await expect(page.getByRole('alert')).toHaveText('Неверный логин или пароль.');
  await expect(page.getByRole('navigation', { name: 'Основная навигация' })).toHaveCount(0);

  await login(page, 'initiator');
  const nav = page.getByRole('navigation', { name: 'Основная навигация' });
  await expect(nav.getByRole('link')).toHaveText(['Мои задания', 'Создать задание', 'Отчёт выполненных']);
  await expect(page.getByRole('heading', { name: 'Мои задания', level: 1 })).toBeVisible();
  // Учётные данные не попадают в хранилища браузера и адрес.
  const storage = await page.evaluate(() => ({
    local: window.localStorage.length,
    session: window.sessionStorage.length,
    cookie: document.cookie,
    url: window.location.href,
  }));
  expect(storage).toEqual({ local: 0, session: 0, cookie: '', url: expect.not.stringMatching(/demo|Basic/) });

  await page.getByRole('button', { name: 'Выйти' }).click();
  await expect(page.getByText(/Вы вышли из системы/)).toBeVisible();

  await login(page, 'operator');
  await expect(nav.getByRole('link')).toHaveText(['Очередь проблем', 'Все задания', 'Журнал результатов']);
  await expect(page.getByRole('heading', { name: 'Очередь проблем', level: 1 })).toBeVisible();
  await expect(page.getByRole('link', { name: 'Создать задание' })).toHaveCount(0);

  // Перезагрузка требует нового входа: сессия жила только в памяти вкладки.
  await page.reload();
  await expect(page.getByRole('heading', { name: 'Вход' })).toBeVisible();
});

test('2. потерянный ответ после commit: повтор тем же ключом, в backend одно задание', async ({ page, request }) => {
  const title = uniqueTitle('потерянный ответ');
  const keys: string[] = [];
  page.on('request', (r) => {
    if (r.method() === 'POST' && r.url().endsWith('/backend/api/initiator/tasks')) keys.push(r.headers()['idempotency-key'] ?? '');
  });
  let dropped = false;
  // Fault транспорта, не mock: запрос доходит до настоящего backend и фиксируется, браузер теряет только ответ.
  await page.route('**/backend/api/initiator/tasks', async (route) => {
    if (route.request().method() !== 'POST' || dropped) return route.continue();
    dropped = true;
    const real = await route.fetch();
    expect(real.status()).toBe(201);
    await route.abort('connectionreset');
  });

  await login(page, 'initiator');
  await page.getByRole('link', { name: 'Создать задание' }).first().click();
  await page.getByLabel('Название').fill(title);
  await page.getByLabel('Описание').fill('Ответ на первую отправку будет потерян');
  await page.getByRole('button', { name: 'Создать задание' }).click();

  await expect(page.getByRole('heading', { name: 'Результат отправки неизвестен' })).toBeVisible();
  await expect(page.getByLabel('Название')).toHaveValue(title);
  await page.getByRole('button', { name: 'Повторить ту же отправку' }).click();
  await expect(page.getByRole('heading', { name: 'Задание уже было создано' })).toBeVisible();

  expect(keys).toHaveLength(2);
  expect(keys[0]).toMatch(/^[0-9a-f-]{36}$/);
  expect(keys[1]).toBe(keys[0]);
  const list = await backendGet<{ items: Array<{ title: string }> }>(request, 'initiator', '/api/initiator/tasks?size=100');
  expect(list.items.filter((t) => t.title === title)).toHaveLength(1);
});

test('3. happy path: «В работе» до callback COMPLETED, затем «Выполнено» и отчёт', async ({ page, request }) => {
  // Задержка результата делает промежуточное состояние наблюдаемым (результат всё равно присылает эмулятор).
  await setFaultPlan(request, { resultMode: 'DELAYED', resultRemaining: 1, resultDelayMs: 8000 });
  const title = uniqueTitle('happy path');
  await login(page, 'initiator');
  const taskId = await createTaskViaUi(page, title, 'Обычное исполнение во внешней системе');

  await expect(page.getByRole('heading', { name: 'В работе', level: 2 })).toBeVisible();
  await expect(page.getByText('Принято внешней системой, ожидается результат.')).toBeVisible();
  await expect(page.getByText('Приём внешней системой ещё не означает выполнение')).toBeVisible();
  await expect(page.locator('.badge--success')).toHaveCount(0);

  // Автообновление карточки показывает исход после callback.
  await expect(page.getByRole('heading', { name: 'Выполнено', level: 2 })).toBeVisible({ timeout: 60_000 });
  await expect(page.locator('.badge--success')).toContainText('Выполнено');
  const audit = await backendGet<{ events: Array<{ eventType: string }> }>(request, 'operator', `/api/operator/tasks/${taskId}/audit`);
  expect(audit.events.map((e) => e.eventType)).toEqual(expect.arrayContaining(['DELIVERY_ACKNOWLEDGED', 'EXECUTION_CONFIRMED']));

  await page.getByRole('link', { name: 'Отчёт выполненных' }).click();
  await expect(page.getByRole('link', { name: title })).toBeVisible();
});

test('4. CONTENT_REJECTED → инцидент → ручной повтор → выполнено одним исполнением', async ({ page, browser, request }) => {
  await setFaultPlan(request, { deliveryMode: 'CONTENT_REJECTED', deliveryRemaining: 1 });
  const title = uniqueTitle('отказ и ручной повтор');
  await login(page, 'initiator');
  const taskId = await createTaskViaUi(page, title);
  await expect(page.getByRole('heading', { name: 'Возникла проблема' })).toBeVisible({ timeout: 60_000 });
  await expect(page.locator('main')).not.toContainText(/HTTP_422|PARKED|CONTENT_REJECTED/);

  const op = await operatorPage(browser);
  await expect(op.getByRole('link', { name: title })).toBeVisible();
  await op.getByRole('link', { name: title }).click();
  await expect(op.getByRole('heading', { name: title, level: 1 })).toBeVisible();
  await expect(op.locator('[data-outcome="PERMANENT_ERROR"]')).toContainText('Отказ внешней системы');

  await resetFaults(request);
  const retry = op.getByRole('form', { name: 'Ручной повтор доставки' });
  await expect(retry).toContainText('не подтверждение');
  await retry.getByRole('button', { name: 'Запланировать повтор' }).click();
  await expect(retry.getByText('Укажите причину')).toBeVisible();
  await retry.getByLabel('Причина (обязательно)').fill('Партнёр исправил справочник');
  await retry.getByRole('button', { name: 'Запланировать повтор' }).click();
  await expect(op.locator('.notice')).toContainText('Ручной повтор запланирован');

  await waitForBusinessStatus(request, taskId, 'COMPLETED');
  await op.getByRole('button', { name: 'Обновить всё' }).click();
  await expect(op.locator('[data-trigger="MANUAL"]')).toContainText('Попытка 2');
  await expect(op.locator('[data-trigger="MANUAL"]')).toContainText('Ручной повтор');
  await expect(op.locator('[data-event-type="MANUAL_RETRY_REQUESTED"]')).toContainText('Партнёр исправил справочник');
  await expect(op.getByRole('region', { name: 'Кратко' }).locator('.status-line .badge--success')).toContainText('Выполнено');
  expect(await executionCount(request, taskId)).toBe(1);

  await expect(page.getByRole('heading', { name: 'Выполнено', level: 2 })).toBeVisible({ timeout: 30_000 });
});

test('5. закрытие без результата: у инициатора не успех, в отчёте нет, аудит с оператором и причиной', async ({ page, browser, request }) => {
  await setFaultPlan(request, { deliveryMode: 'CONTENT_REJECTED', deliveryRemaining: 1 });
  const title = uniqueTitle('закрытие без результата');
  const taskId = await createTaskViaApi(request, title);
  await waitForBusinessStatus(request, taskId, 'ACTION_REQUIRED');
  await resetFaults(request);

  // Deep-link в новой вкладке: сначала вход, затем открывается запрошенная карточка.
  const op = await (await browser.newContext()).newPage();
  await op.goto(`/#/operator/tasks/${taskId}`);
  await expect(op.getByRole('heading', { name: 'Вход' })).toBeVisible();
  await op.getByLabel('Логин').fill('operator');
  await op.getByLabel('Пароль').fill('operator-demo');
  await op.getByRole('button', { name: 'Войти' }).click();
  await expect(op.getByRole('heading', { name: title, level: 1 })).toBeVisible();

  const resolve = op.getByRole('form', { name: 'Закрыть инцидент без результата' });
  await resolve.getByLabel('Причина (обязательно)').fill('Партнёр отменил операцию');
  await resolve.getByRole('button', { name: 'Закрыть без результата…' }).click();
  const dialog = op.getByRole('dialog', { name: 'Закрыть инцидент без результата?' });
  await expect(dialog).toContainText('Внешний результат не создаётся.');
  await dialog.getByRole('button', { name: 'Подтверждаю: закрыть без результата' }).click();
  await expect(op.locator('.notice')).toContainText('Инцидент закрыт без результата. Исполнение не подтверждено.');

  const resolvedEvent = op.locator('[data-event-type="INCIDENT_RESOLVED_WITHOUT_RESULT"]');
  await expect(resolvedEvent).toContainText('operator (Оператор интеграции)');
  await expect(resolvedEvent).toContainText('Партнёр отменил операцию');
  await expect(op.locator('[data-incident-state="RESOLVED_WITHOUT_RESULT"]')).toContainText('Закрыт оператором без результата');

  await login(page, 'initiator');
  await page.evaluate((id) => {
    window.location.hash = `#/tasks/${id}`;
  }, taskId);
  await expect(page.getByRole('heading', { name: 'Проблема закрыта без подтверждения результата' })).toBeVisible();
  await expect(page.locator('.badge--success')).toHaveCount(0);
  await page.getByRole('link', { name: 'Отчёт выполненных' }).click();
  await expect(page.getByRole('heading', { name: 'Отчёт выполненных', level: 1 })).toBeVisible();
  await expect(page.getByRole('link', { name: title })).toHaveCount(0);
  const report = await backendGet<{ items: Array<{ taskId: string }> }>(request, 'initiator', '/api/initiator/reports/completed?size=100');
  expect(report.items.some((t) => t.taskId === taskId)).toBe(false);
});

test('6. сверка: сохранённый итог показан по-русски, ничего не исправляет', async ({ browser, request }) => {
  const title = uniqueTitle('сверка');
  const taskId = await createTaskViaApi(request, title);
  await waitForBusinessStatus(request, taskId, 'COMPLETED');

  const op = await operatorPage(browser);
  await op.getByRole('link', { name: 'Все задания' }).click();
  await op.getByRole('link', { name: title }).click();
  const actions = op.getByRole('region', { name: 'Действия' });
  await expect(actions).toContainText('ничего не исправляет');
  await actions.getByRole('button', { name: 'Сверить с внешней системой' }).click();
  await expect(op.locator('.notice')).toContainText(/Сверка выполнена: (Совпадает|Найдены расхождения)\. Ничего не исправлено\./);
  const run = op.locator('[data-run-status]').first();
  await expect(run).toBeVisible();
  const status = await run.getAttribute('data-run-status');
  expect(['MATCHED', 'DISCREPANCIES_FOUND']).toContain(status);
  await expect(run).toContainText(status === 'MATCHED' ? 'Совпадает' : 'Найдены расхождения');
  await expect(run).toContainText('operator');
  const runs = await backendGet<Array<{ status: string }>>(request, 'operator', `/api/operator/tasks/${taskId}/reconciliations`);
  expect(runs[0]?.status).toBe(status);
  // Сверка не изменила бизнес-исход.
  await waitForBusinessStatus(request, taskId, 'COMPLETED');
});
