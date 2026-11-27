#!/usr/bin/env node
/**
 * Воспроизводимый запуск Playwright E2E на настоящем Compose-стеке.
 *
 * - отдельный Compose project (`rte-e2e`), свои порты (23000/28080/28081) и свои volumes — пользовательский стек
 *   `reliable-task-exchange` не затрагивается;
 * - ожидание health с ограничением по времени (`docker compose up --wait --wait-timeout`);
 * - при ошибке — логи Compose в игнорируемый `test-results/compose-logs.txt`;
 * - в `finally` (и по Ctrl+C) удаляется только свой стек вместе с его volumes.
 *
 * Аргументы после `--` передаются Playwright (например, `npm run e2e -- --grep "сверка"`).
 */
import { spawnSync } from 'node:child_process';
import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const frontendDir = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const repoRoot = resolve(frontendDir, '..');
const project = process.env.RTE_E2E_PROJECT ?? 'rte-e2e';
const ports = {
  FRONTEND_PORT: process.env.RTE_E2E_FRONTEND_PORT ?? '23000',
  BACKEND_PORT: process.env.RTE_E2E_BACKEND_PORT ?? '28080',
  EMULATOR_PORT: process.env.RTE_E2E_EMULATOR_PORT ?? '28081',
};
const waitTimeout = process.env.RTE_E2E_WAIT_TIMEOUT ?? '600';
const env = { ...process.env, ...ports, RTE_HOST_BIND_ADDRESS: '127.0.0.1' };
const composeBase = ['compose', '-p', project, '-f', join(repoRoot, 'docker-compose.yml')];
const artifacts = join(frontendDir, 'test-results');

function run(cmd, args, options = {}) {
  const result = spawnSync(cmd, args, { stdio: 'inherit', env, shell: false, ...options });
  if (result.error) throw result.error;
  return result.status ?? 1;
}

function compose(args, options) {
  return run('docker', [...composeBase, ...args], options);
}

function saveLogs(reason) {
  mkdirSync(artifacts, { recursive: true });
  const logs = spawnSync('docker', [...composeBase, 'logs', '--no-color', '--timestamps'], {
    env,
    encoding: 'utf8',
    maxBuffer: 64 * 1024 * 1024,
  });
  const file = join(artifacts, 'compose-logs.txt');
  writeFileSync(file, `# ${reason}\n${logs.stdout ?? ''}\n${logs.stderr ?? ''}`);
  console.error(`[e2e] логи Compose сохранены: ${file}`);
}

let cleaned = false;
function cleanup() {
  if (cleaned) return;
  cleaned = true;
  console.log(`[e2e] удаление стека ${project} и его volumes`);
  compose(['down', '-v', '--remove-orphans']);
}

process.on('SIGINT', () => {
  cleanup();
  process.exit(130);
});
process.on('SIGTERM', () => {
  cleanup();
  process.exit(143);
});

let exitCode = 1;
try {
  console.log(`[e2e] Compose project ${project}, порты ${JSON.stringify(ports)}`);
  compose(['down', '-v', '--remove-orphans']); // остатки прерванного прошлого прогона этого же проекта
  if (compose(['up', '-d', '--build', '--wait', '--wait-timeout', waitTimeout]) !== 0) {
    saveLogs('стек не стал healthy');
    throw new Error('Compose stack did not become healthy');
  }
  const playwrightArgs = process.argv.slice(2);
  const npx = process.platform === 'win32' ? 'npx.cmd' : 'npx';
  exitCode = run(npx, ['playwright', 'test', ...playwrightArgs], {
    cwd: frontendDir,
    env: { ...env, E2E_BASE_URL: `http://127.0.0.1:${ports.FRONTEND_PORT}` },
    shell: process.platform === 'win32',
  });
  if (exitCode !== 0) saveLogs(`playwright завершился с кодом ${exitCode}`);
} catch (error) {
  console.error(`[e2e] ${error instanceof Error ? error.message : String(error)}`);
  exitCode = exitCode === 0 ? 1 : exitCode;
} finally {
  cleanup();
}
process.exit(exitCode);
