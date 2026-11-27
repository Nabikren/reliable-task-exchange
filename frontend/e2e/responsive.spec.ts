import { expect, test, type Page } from '@playwright/test';
import {
  brokenWords,
  createTaskViaApi,
  expectNoHorizontalOverflow,
  login,
  resetFaults,
  setFaultPlan,
  uniqueTitle,
  waitForQuietDelivery,
  waitForBusinessStatus,
} from './helpers';

/**
 * 7. Ширины 390×844, 1280×800 и 1440×900: вход, списки, карточки и формы действий доступны без горизонтальной
 * прокрутки страницы, без разрывов обычных слов и без необработанных ошибок в консоли. Скриншоты сохраняются в
 * игнорируемый test-results/screenshots.
 */
const VIEWPORTS = [
  { name: 'mobile-390', width: 390, height: 844 },
  { name: 'desktop-1280', width: 1280, height: 800 },
  { name: 'desktop-1440', width: 1440, height: 900 },
] as const;

let problemTaskId = '';
let problemTitle = '';

test.beforeAll(async ({ request }) => {
  await resetFaults(request);
  await waitForQuietDelivery(request);
  await setFaultPlan(request, { deliveryMode: 'CONTENT_REJECTED', deliveryRemaining: 1 });
  // Очень длинное название без пробелов проверяет переносы.
  problemTitle = `${uniqueTitle('адаптивность')} ${'Оченьдлинноеслово'.repeat(8)}`;
  problemTaskId = await createTaskViaApi(request, problemTitle);
  await waitForBusinessStatus(request, problemTaskId, 'ACTION_REQUIRED');
  await resetFaults(request);
});

function watchErrors(page: Page): string[] {
  const errors: string[] = [];
  page.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
  page.on('console', (m) => {
    if (m.type() === 'error') errors.push(`console: ${m.text()}`);
  });
  return errors;
}

async function check(page: Page, viewport: string, step: string) {
  await expectNoHorizontalOverflow(page, `${viewport}/${step}`);
  expect(await brokenWords(page), `разрыв обычных слов: ${viewport}/${step}`).toEqual([]);
  await page.screenshot({ path: `test-results/screenshots/${viewport}-${step}.png`, fullPage: true });
}

for (const vp of VIEWPORTS) {
  test(`7. ${vp.name}: основные экраны без горизонтального overflow и ошибок`, async ({ page }) => {
    await page.setViewportSize({ width: vp.width, height: vp.height });
    const errors = watchErrors(page);

    await page.goto('/');
    await expect(page.getByRole('heading', { name: 'Вход' })).toBeVisible();
    await check(page, vp.name, '01-login');

    await login(page, 'initiator');
    await expect(page.getByRole('heading', { name: 'Мои задания', level: 1 })).toBeVisible();
    await expect(page.getByRole('link', { name: problemTitle })).toBeVisible();
    await check(page, vp.name, '02-initiator-list');

    await page.getByRole('link', { name: problemTitle }).click();
    await expect(page.getByRole('heading', { name: 'Возникла проблема' })).toBeVisible();
    await check(page, vp.name, '03-initiator-detail');

    await page.getByRole('navigation', { name: 'Основная навигация' }).getByRole('link', { name: 'Создать задание' }).click();
    await expect(page.getByLabel('Название')).toBeVisible();
    await page.getByRole('button', { name: 'Создать задание' }).click();
    await expect(page.getByText('Укажите название')).toBeVisible();
    await check(page, vp.name, '04-initiator-create');

    await page.getByRole('link', { name: 'Отчёт выполненных' }).click();
    await expect(page.getByRole('heading', { name: 'Отчёт выполненных', level: 1 })).toBeVisible();
    await check(page, vp.name, '05-initiator-report');

    await page.getByRole('button', { name: 'Выйти' }).click();
    await login(page, 'operator');
    await expect(page.getByRole('heading', { name: 'Очередь проблем', level: 1 })).toBeVisible();
    await check(page, vp.name, '06-operator-queue');

    await page.getByRole('link', { name: 'Все задания' }).click();
    await expect(page.getByRole('heading', { name: 'Все задания', level: 1 })).toBeVisible();
    await expect(page.getByRole('link', { name: problemTitle })).toBeVisible();
    await check(page, vp.name, '07-operator-tasks');

    await page.getByRole('link', { name: problemTitle }).click();
    await expect(page.getByRole('form', { name: 'Ручной повтор доставки' })).toBeVisible();
    await expect(page.getByRole('form', { name: 'Закрыть инцидент без результата' })).toBeVisible();
    await expect(page.getByText('Попытка 1')).toBeVisible();
    await page.locator('details.tech summary').first().click();
    await check(page, vp.name, '08-operator-detail');

    const resolve = page.getByRole('form', { name: 'Закрыть инцидент без результата' });
    await resolve.getByLabel('Причина (обязательно)').fill('Проверка диалога');
    await resolve.getByRole('button', { name: 'Закрыть без результата…' }).click();
    const dialog = page.getByRole('dialog', { name: 'Закрыть инцидент без результата?' });
    await expect(dialog).toBeVisible();
    // G03-P2-001: начальный фокус — безопасная «Отмена», не необратимое подтверждение.
    await expect(dialog.getByRole('button', { name: 'Отмена' })).toBeFocused();
    await expect(dialog.getByRole('button', { name: 'Подтверждаю: закрыть без результата' })).not.toBeFocused();
    await check(page, vp.name, '09-operator-dialog');
    await page.keyboard.press('Escape');
    await expect(dialog).toHaveCount(0);
    await expect(resolve.getByRole('button', { name: 'Закрыть без результата…' })).toBeFocused();

    await page.getByRole('link', { name: 'Журнал результатов' }).click();
    await expect(page.getByRole('heading', { name: 'Журнал результатов', level: 1 })).toBeVisible();
    await check(page, vp.name, '10-operator-receipts');

    expect(errors).toEqual([]);
  });
}
