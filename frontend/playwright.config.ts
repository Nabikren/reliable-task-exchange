import { defineConfig, devices } from '@playwright/test';

/**
 * E2E против настоящего Compose-стека (frontend + backend + emulator + две PostgreSQL). Стек поднимает и удаляет
 * `e2e/run-e2e.mjs` в отдельном Compose-проекте; без него можно указать свой стенд через E2E_BASE_URL.
 * Артефакты (trace/screenshot/video) сохраняются только при падении — в игнорируемый `test-results/`.
 */
export default defineConfig({
  testDir: './e2e',
  testMatch: /.*\.spec\.ts$/,
  outputDir: './test-results/playwright',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  timeout: 120_000,
  expect: { timeout: 20_000 },
  reporter: [['list'], ['html', { outputFolder: 'playwright-report', open: 'never' }]],
  use: {
    baseURL: process.env.E2E_BASE_URL ?? 'http://127.0.0.1:23000',
    locale: 'ru-RU',
    timezoneId: 'Europe/Moscow',
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    video: 'retain-on-failure',
    actionTimeout: 15_000,
    navigationTimeout: 30_000,
  },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'], viewport: { width: 1280, height: 800 } } }],
});
