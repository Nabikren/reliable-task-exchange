import { expect, test, type Page, type Route } from '@playwright/test';
import {
  activeElement,
  backendGet,
  brokenWords,
  createTaskViaApi,
  expectNoHorizontalOverflow,
  login,
  loginHere,
  resetFaults,
  setFaultPlan,
  uniqueTitle,
  waitForBusinessStatus,
  waitForQuietDelivery,
} from './helpers';

/**
 * Регрессии замечаний G03 (C07) на настоящем стеке: фактические запросы, состояние backend, фокус, координаты.
 */
test.beforeEach(async ({ request }) => {
  await resetFaults(request);
  await waitForQuietDelivery(request);
});

test.afterEach(async ({ request }) => {
  await waitForQuietDelivery(request);
  await resetFaults(request);
});

const shownTaskIds = (page: Page) =>
  page.locator('[data-task-id]').evaluateAll((els) => els.map((el) => el.getAttribute('data-task-id')));
const pageCaption = (page: Page) => page.getByRole('navigation', { name: 'Страницы' }).locator('span');

async function rejectedTask(request: Parameters<typeof createTaskViaApi>[0], label: string) {
  await setFaultPlan(request, { deliveryMode: 'CONTENT_REJECTED', deliveryRemaining: 1 });
  const taskId = await createTaskViaApi(request, uniqueTitle(label));
  await waitForBusinessStatus(request, taskId, 'ACTION_REQUIRED');
  await resetFaults(request);
  return taskId;
}

test('A1 (G03-P2-001). Два Enter в диалоге закрытия: 0 POST, инцидент открыт; явное подтверждение — 1 POST', async ({ page, request }) => {
  const taskId = await rejectedTask(request, 'двойной Enter');
  const resolvePosts: string[] = [];
  page.on('request', (r) => {
    if (r.method() === 'POST' && r.url().includes(`/api/operator/tasks/${taskId}/resolve-without-result`)) resolvePosts.push(r.url());
  });
  await login(page, 'operator');
  await page.goto(`/#/operator/tasks/${taskId}`);
  const form = page.getByRole('form', { name: 'Закрыть инцидент без результата' });
  await form.getByLabel('Причина (обязательно)').fill('Проверка двойного Enter');
  const opener = form.getByRole('button', { name: 'Закрыть без результата…' });
  await opener.focus();
  await page.keyboard.press('Enter');
  const dialog = page.getByRole('dialog', { name: 'Закрыть инцидент без результата?' });
  await expect(dialog).toBeVisible();
  await expect(dialog.getByRole('button', { name: 'Отмена' })).toBeFocused();
  await expect(dialog.getByRole('button', { name: 'Подтверждаю: закрыть без результата' })).not.toBeFocused();
  await page.keyboard.press('Enter');
  await expect(dialog).toHaveCount(0);
  await expect(opener).toBeFocused();
  await page.waitForTimeout(500);
  expect(resolvePosts).toHaveLength(0);
  const afterEnters = await backendGet<{ incidents: Array<{ state: string }> }>(request, 'operator', `/api/operator/tasks/${taskId}/result`);
  expect(afterEnters.incidents.map((i) => i.state)).toEqual(['OPEN']);

  // Явный выбор с клавиатуры: Shift+Tab с «Отмена» на подтверждение, Enter.
  await page.keyboard.press('Enter');
  await expect(dialog.getByRole('button', { name: 'Отмена' })).toBeFocused();
  await page.keyboard.press('Shift+Tab');
  await expect(dialog.getByRole('button', { name: 'Подтверждаю: закрыть без результата' })).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(page.locator('.notice')).toHaveText('Инцидент закрыт без результата. Исполнение не подтверждено.');
  expect(resolvePosts).toHaveLength(1);
  const after = await backendGet<{ incidents: Array<{ state: string }> }>(request, 'operator', `/api/operator/tasks/${taskId}/result`);
  expect(after.incidents.map((i) => i.state)).toEqual(['RESOLVED_WITHOUT_RESULT']);
});

test('A2 (G03-P3-001). Пагинация: задержка и ошибка не смешивают подпись и строки; повтор берёт страницу 2', async ({ page, request }) => {
  for (let i = 0; i < 21; i++) await createTaskViaApi(request, uniqueTitle(`пагинация ${i + 1}`));
  await login(page, 'initiator');
  await expect(page.getByRole('heading', { name: 'Мои задания', level: 1 })).toBeVisible();
  await expect(pageCaption(page)).toHaveText(/^Страница 1 из \d+$/);
  const page1 = await shownTaskIds(page);
  expect(page1).toHaveLength(20);

  // Задержанный ответ страницы 2.
  let release: () => void = () => {};
  const gate = new Promise<void>((r) => (release = r));
  const delayPage2 = async (route: Route) => {
    await gate;
    await route.continue();
  };
  await page.route(/\/backend\/api\/initiator\/tasks\?page=1&/, delayPage2);
  await page.getByRole('button', { name: 'Вперёд →' }).click();
  await expect(page.getByText('Загружается страница 2…')).toBeVisible();
  await expect(pageCaption(page)).toHaveText(/^Страница 1 из/);
  expect(await shownTaskIds(page)).toEqual(page1);
  release();
  await expect(pageCaption(page)).toHaveText(/^Страница 2 из/);
  const page2 = await shownTaskIds(page);
  expect(page2.filter((id) => page1.includes(id))).toEqual([]);
  await page.unroute(/\/backend\/api\/initiator\/tasks\?page=1&/, delayPage2);

  // Ошибка перехода: назад на 1, затем обрыв ответа страницы 2.
  await page.getByRole('button', { name: '← Назад' }).click();
  await expect(pageCaption(page)).toHaveText(/^Страница 1 из/);
  const failPage2 = (route: Route) => route.abort('connectionreset');
  await page.route(/\/backend\/api\/initiator\/tasks\?page=1&/, failPage2);
  await page.getByRole('button', { name: 'Вперёд →' }).click();
  const alert = page.getByRole('alert');
  await expect(alert).toContainText('Страница 2 не загрузилась');
  await expect(pageCaption(page)).toHaveText(/^Страница 1 из/);
  expect(await shownTaskIds(page)).toEqual(page1);
  await page.unroute(/\/backend\/api\/initiator\/tasks\?page=1&/, failPage2);
  const retried = page.waitForRequest(/\/backend\/api\/initiator\/tasks\?page=1&/);
  await alert.getByRole('button', { name: 'Повторить загрузку страницы 2' }).click();
  await retried;
  await expect(pageCaption(page)).toHaveText(/^Страница 2 из/);
  expect(await shownTaskIds(page)).toEqual(page2);
});

test('A3 (G03-P3-002). Выход с карточки инициатора: оператор попадает в свою очередь; «Назад» не показывает данных', async ({ page, request }) => {
  const taskId = await createTaskViaApi(request, uniqueTitle('выход'));
  await login(page, 'initiator');
  await page.goto(`/#/tasks/${taskId}`);
  await expect(page.getByText('Номер задания')).toBeVisible();
  await page.getByRole('button', { name: 'Выйти' }).click();
  await expect(page.getByRole('heading', { name: 'Вход' })).toBeVisible();
  expect(new URL(page.url()).hash).toMatch(/^(#\/?)?$/);

  await page.goBack();
  await expect(page.getByRole('heading', { name: 'Вход' })).toBeVisible();
  await expect(page.getByText('Номер задания')).toHaveCount(0);

  await loginHere(page, 'operator');
  await expect(page.getByRole('heading', { name: 'Очередь проблем', level: 1 })).toBeVisible();
  await expect(page.getByText('Раздел недоступен')).toHaveCount(0);
  expect(new URL(page.url()).hash).toBe('#/operator/incidents');

  await page.reload();
  await expect(page.getByRole('heading', { name: 'Вход' })).toBeVisible();
});

test('A4 (G03-P3-003). Фокус: «Обновить» во время запроса и после; после создания — заголовок результата', async ({ page }) => {
  await login(page, 'initiator');
  await expect(page.getByRole('heading', { name: 'Мои задания', level: 1 })).toBeVisible();
  let release: () => void = () => {};
  const gate = new Promise<void>((r) => (release = r));
  const delay = async (route: Route) => {
    await gate;
    await route.continue();
  };
  await page.route(/\/backend\/api\/initiator\/tasks\?page=0&/, delay);
  const refresh = page.getByRole('button', { name: 'Обновить' });
  await refresh.focus();
  await page.keyboard.press('Enter');
  await expect(page.getByRole('button', { name: 'Обновление…' })).toHaveAttribute('aria-busy', 'true');
  expect(await activeElement(page)).toEqual({ tag: 'BUTTON', text: 'Обновление…' });
  release();
  await expect(page.getByRole('button', { name: 'Обновить' })).toBeFocused();
  await page.unroute(/\/backend\/api\/initiator\/tasks\?page=0&/, delay);

  await page.getByRole('navigation', { name: 'Основная навигация' }).getByRole('link', { name: 'Создать задание' }).click();
  await page.getByLabel('Название').fill(uniqueTitle('фокус после создания'));
  await page.getByLabel('Описание').fill('Проверка фокуса');
  await page.getByRole('button', { name: 'Создать задание' }).press('Enter');
  await expect(page.getByRole('heading', { name: 'Задание создано' })).toBeFocused();
  expect((await activeElement(page)).tag).toBe('H2');
});

test('A5 (G03-P3-004). Health: время проверки обновляется, но live-region не меняется без смены состояния', async ({ page }) => {
  await page.goto('/');
  const indicators = page.locator('.health');
  await expect(indicators).toHaveCount(2);
  await expect(page.locator('.health[data-health-state="UP"]')).toHaveCount(2);
  for (const attr of ['role', 'aria-live']) {
    expect(await indicators.evaluateAll((els, a) => els.filter((e) => e.hasAttribute(a)).length, attr)).toBe(0);
  }
  const firstTime = await page.locator('.health__time').first().textContent();
  await page.evaluate(() => {
    const w = window as unknown as { __liveMutations: number };
    w.__liveMutations = 0;
    const observer = new MutationObserver((records) => (w.__liveMutations += records.length));
    document.querySelectorAll('.health [role="status"]').forEach((el) =>
      observer.observe(el, { subtree: true, childList: true, characterData: true }),
    );
  });
  await expect(page.locator('.health__time').first()).not.toHaveText(firstTime ?? '', { timeout: 25_000 });
  expect(await page.evaluate(() => (window as unknown as { __liveMutations: number }).__liveMutations)).toBe(0);
  expect(await page.locator('.health [role="status"]').allTextContents()).toEqual(['', '']);
});

for (const vp of [
  { width: 1280, height: 800 },
  { width: 1440, height: 900 },
]) {
  test(`A6 (G03-P3-005). ${vp.width}: обычные слова в карточке выполненного задания не рвутся, overflow нет`, async ({ page, request }) => {
    const title = `${uniqueTitle('переносы')} Длинноесловобезпробеловпревышающееширинулюбогоэкранаитребующеепереноса и обычные слова`;
    const taskId = await createTaskViaApi(request, title);
    await waitForBusinessStatus(request, taskId, 'COMPLETED');
    await page.setViewportSize(vp);
    await login(page, 'operator');
    await page.goto(`/#/operator/tasks/${taskId}`);
    await expect(page.getByRole('heading', { name: 'Подтверждённое исполнение' })).toBeVisible();
    await expect(page.getByText('Исполнение завершено').first()).toBeVisible();
    expect(await brokenWords(page)).toEqual([]);
    await expectNoHorizontalOverflow(page, `A6 ${vp.width}`);
    await page.screenshot({ path: `test-results/screenshots/A6-operator-completed-${vp.width}.png`, fullPage: true });
  });
}

test('A7 (G03-P3-006). 390×844: действия оператора сразу после краткого состояния, до попыток и журнала', async ({ page, request }) => {
  const taskId = await rejectedTask(request, 'mobile-действия');
  await page.setViewportSize({ width: 390, height: 844 });
  await login(page, 'operator');
  await page.goto('/#/operator/tasks');
  const row = page.locator(`tr[data-task-id="${taskId}"]`);
  await expect(row.locator('[data-status="ACTION_REQUIRED"]')).toHaveText(/^!?Нужен оператор$/);
  await page.goto(`/#/operator/tasks/${taskId}`);
  await expect(page.getByText('Попытка 1')).toBeVisible();
  await expect(page.getByRole('region', { name: 'Кратко' }).locator('[data-status="ACTION_REQUIRED"]')).toHaveText(/^!?Нужен оператор$/);
  await expect(page.getByText('Возникла проблема, её разбирает оператор')).toHaveCount(0);

  const top = async (name: string) => (await page.getByRole('heading', { name, level: 2 }).boundingBox())?.y ?? Number.NaN;
  const y = {
    summary: await top('Кратко'),
    actions: await top('Действия'),
    task: await top('Задание и доставка'),
    attempts: await top('Попытки доставки'),
    audit: await top('Журнал событий'),
    runs: await test.step('история', () => top('История сверок')),
  };
  test.info().annotations.push({ type: 'mobile-y', description: JSON.stringify(y) });
  expect(y.summary).toBeLessThan(y.actions);
  expect(y.actions).toBeLessThan(y.task);
  expect(y.actions).toBeLessThan(y.attempts);
  expect(y.actions).toBeLessThan(y.audit);
  expect(y.actions).toBeLessThan(y.runs);
  // Форма повтора начинается в пределах двух экранов, а не после журнала (в G03 — Y≈2664 из 3830).
  const retryForm = await page.getByRole('form', { name: 'Ручной повтор доставки' }).boundingBox();
  expect(retryForm?.y ?? Number.NaN).toBeLessThan(2 * 844);
  await expectNoHorizontalOverflow(page, 'A7 390');
  await page.screenshot({ path: 'test-results/screenshots/A7-operator-detail-390.png', fullPage: true });
});
