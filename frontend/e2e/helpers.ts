import { randomUUID } from 'node:crypto';
import { expect, type APIRequestContext, type Page } from '@playwright/test';

/** Публичные учётки локального демо-стенда (не секреты). */
export const DEMO = {
  initiator: { username: 'initiator', password: 'initiator-demo' },
  operator: { username: 'operator', password: 'operator-demo' },
} as const;
export type DemoRole = keyof typeof DEMO;

/** Уникальный префикс прогона: тесты не зависят от данных прошлых запусков. */
export const RUN = `E2E-${Date.now().toString(36)}-${randomUUID().slice(0, 6)}`;
export const uniqueTitle = (label: string) => `${RUN} ${label} ${randomUUID().slice(0, 8)}`;

const basic = (role: DemoRole) =>
  `Basic ${Buffer.from(`${DEMO[role].username}:${DEMO[role].password}`).toString('base64')}`;

export async function login(page: Page, role: DemoRole) {
  await page.goto('/');
  await page.getByLabel('Логин').fill(DEMO[role].username);
  await page.getByLabel('Пароль').fill(DEMO[role].password);
  await page.getByRole('button', { name: 'Войти' }).click();
  await expect(page.getByRole('button', { name: 'Выйти' })).toBeVisible();
}

/** Прямые проверки через настоящий backend API (через тот же frontend-proxy). */
export async function backendGet<T>(request: APIRequestContext, role: DemoRole, path: string): Promise<T> {
  const response = await request.get(`/backend${path}`, { headers: { Authorization: basic(role) } });
  expect(response.status(), `GET ${path}`).toBe(200);
  return (await response.json()) as T;
}

export async function createTaskViaApi(request: APIRequestContext, title: string): Promise<string> {
  const response = await request.post('/backend/api/initiator/tasks', {
    headers: { Authorization: basic('initiator'), 'Idempotency-Key': randomUUID() },
    data: { title, description: `Создано E2E (${RUN})` },
  });
  expect(response.status()).toBe(201);
  return ((await response.json()) as { task: { taskId: string } }).task.taskId;
}

export async function businessStatus(request: APIRequestContext, taskId: string): Promise<string> {
  return (await backendGet<{ businessStatus: string }>(request, 'initiator', `/api/initiator/tasks/${taskId}`))
    .businessStatus;
}

export async function waitForBusinessStatus(request: APIRequestContext, taskId: string, status: string) {
  await expect.poll(() => businessStatus(request, taskId), { timeout: 60_000, intervals: [500, 1000, 2000] }).toBe(status);
}

/**
 * Ждать, пока на стенде не останется заданий в ожидании доставки: иначе fault plan, включённый следующим
 * сценарием, мог бы достаться заданию предыдущего (fault расходуется первой принятой доставкой).
 */
export async function waitForQuietDelivery(request: APIRequestContext) {
  await expect
    .poll(
      async () => {
        const list = await backendGet<{ items: Array<{ status: string }> }>(request, 'operator', '/api/operator/tasks?size=100');
        return list.items.filter((t) => t.status === 'PENDING_DELIVERY').length;
      },
      { timeout: 60_000, intervals: [300, 500, 1000] },
    )
    .toBe(0);
}

/** Сброс fault plan эмулятора между сценариями (control API локального стенда). */
export async function resetFaults(request: APIRequestContext) {
  const response = await request.post('/emulator/api/control/fault-plan/reset');
  expect(response.status()).toBe(200);
}

export async function setFaultPlan(
  request: APIRequestContext,
  plan: { deliveryMode?: string; deliveryRemaining?: number; resultMode?: string; resultRemaining?: number; resultDelayMs?: number },
) {
  const response = await request.put('/emulator/api/control/fault-plan', {
    data: {
      deliveryMode: plan.deliveryMode ?? 'NORMAL',
      deliveryRemaining: plan.deliveryRemaining ?? 0,
      resultMode: plan.resultMode ?? 'NORMAL',
      resultRemaining: plan.resultRemaining ?? 0,
      resultDelayMs: plan.resultDelayMs ?? 0,
    },
  });
  expect(response.status()).toBe(200);
}

export async function executionCount(request: APIRequestContext, taskId: string): Promise<number> {
  const response = await request.get(`/emulator/api/diagnostics/execution-count?taskId=${taskId}`);
  expect(response.status()).toBe(200);
  return ((await response.json()) as { executionCount: number }).executionCount;
}

/** Создание через UI; возвращает taskId из адреса карточки. */
export async function createTaskViaUi(page: Page, title: string, description = 'Описание для E2E') {
  await page.getByRole('navigation', { name: 'Основная навигация' }).getByRole('link', { name: 'Создать задание' }).click();
  await page.getByLabel('Название').fill(title);
  await page.getByLabel('Описание').fill(description);
  await page.getByRole('button', { name: 'Создать задание' }).click();
  await expect(page.getByRole('heading', { name: /^Задание (создано|уже было создано)$/ })).toBeVisible();
  await page.getByRole('link', { name: 'Открыть задание' }).click();
  return taskIdFromUrl(page);
}

export function taskIdFromUrl(page: Page): string {
  const match = /#\/(?:operator\/)?tasks\/([0-9a-f-]{36})/.exec(page.url());
  if (!match?.[1]) throw new Error(`taskId не найден в адресе ${page.url()}`);
  return match[1];
}

/** Нет горизонтальной прокрутки страницы. */
export async function expectNoHorizontalOverflow(page: Page, where: string) {
  const { scrollWidth, clientWidth } = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    clientWidth: document.documentElement.clientWidth,
  }));
  expect(scrollWidth, `горизонтальный overflow: ${where}`).toBeLessThanOrEqual(clientWidth);
}

/**
 * Обычные слова (только буквы, 3–24 символа, отделённые пробелом/пунктуацией), разорванные переносом посередине:
 * у такого слова клиентские прямоугольники лежат на разных строках. Машинные значения (code, .break,
 * .wrap-anywhere, .snapshot, ссылки-названия) и действительно непрерывные строки длиннее 24 букв не проверяются.
 */
export async function brokenWords(page: Page, selector = 'main'): Promise<string[]> {
  return page.evaluate((sel) => {
    const out: string[] = [];
    const word = /(?<![\p{L}\p{N}_-])\p{L}{3,24}(?![\p{L}\p{N}_-])/gu;
    for (const root of Array.from(document.querySelectorAll(sel))) {
      const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
      for (let node = walker.nextNode(); node; node = walker.nextNode()) {
        const parent = node.parentElement;
        if (!parent || parent.closest('code, .break, .wrap-anywhere, .snapshot, .task-link, .visually-hidden')) continue;
        const text = node.textContent ?? '';
        for (const match of text.matchAll(word)) {
          const range = document.createRange();
          range.setStart(node, match.index);
          range.setEnd(node, match.index + match[0].length);
          const rects = Array.from(range.getClientRects()).filter((r) => r.width > 0 && r.height > 0);
          if (new Set(rects.map((r) => Math.round(r.top))).size > 1) out.push(match[0]);
        }
      }
    }
    return out;
  }, selector);
}

/** Вход без перехода на «/» (сохраняет текущий адрес, чтобы проверить, куда попадёт пользователь). */
export async function loginHere(page: Page, role: DemoRole) {
  await page.getByLabel('Логин').fill(DEMO[role].username);
  await page.getByLabel('Пароль').fill(DEMO[role].password);
  await page.getByRole('button', { name: 'Войти' }).click();
  await expect(page.getByRole('button', { name: 'Выйти' })).toBeVisible();
}

/** Описание активного элемента: тег и доступное имя (для проверок фокуса). */
export async function activeElement(page: Page): Promise<{ tag: string; text: string }> {
  return page.evaluate(() => {
    const el = document.activeElement;
    return { tag: el?.tagName ?? 'NONE', text: (el?.textContent ?? '').trim() };
  });
}
