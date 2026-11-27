// Профиль registry/ingress: ровно TASKS (5000) различных заданий через настоящий API при VUS (20) одновременных
// пользователях. Каждое намерение — свои title/description и свой Idempotency-Key (ключ не переиспользуется).
// Delivery worker на время seed отключён (RTE_DELIVERY_ENABLED=false): измеряется приём и запись в реестр,
// а не внешнее исполнение.
import exec from 'k6/execution';
import http from 'k6/http';
import { check } from 'k6';
import { BASE_URL, compactSummary, headers, json } from './common.js';

const TASKS = Number(__ENV.TASKS || 5000);
const VUS = Number(__ENV.VUS || 20);
const RUN_ID = __ENV.RUN_ID || `perf-${Date.now()}`;

// Пороги зафиксированы до первого прогона (acceptance локального стенда, не production SLO).
export const options = {
  scenarios: {
    seed: {
      executor: 'shared-iterations',
      vus: VUS,
      iterations: TASKS,
      maxDuration: '10m',
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.001'],
    checks: ['rate>0.999'],
    'http_req_duration{endpoint:create}': ['p(95)<500', 'p(99)<1000'],
    iterations: ['rate>=50'],
  },
  summaryTrendStats: ['min', 'avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  discardResponseBodies: false,
};

export default function () {
  const n = exec.scenario.iterationInTest + 1;
  const key = `${RUN_ID}-${n}-${crypto.randomUUID()}`;
  const payload = JSON.stringify({
    title: `Нагрузка ${RUN_ID} №${n}`,
    description: `Регистрация №${n} из ${TASKS}; профиль registry/ingress; VU ${exec.vu.idInTest}.`,
  });
  const res = http.post(
    `${BASE_URL}/api/initiator/tasks`,
    payload,
    Object.assign(headers('initiator', { 'Content-Type': 'application/json', 'Idempotency-Key': key }), {
      tags: { endpoint: 'create' },
    }),
  );
  const body = json(res);
  check(res, {
    'create: 201 Created': (r) => r.status === 201,
    'create: replayed=false (новое намерение)': () => body !== null && body.replayed === false,
    'create: taskId присутствует': () =>
      body !== null && body.task && typeof body.task.taskId === 'string' && body.task.taskId.length === 36,
    'create: статус IN_PROGRESS': () => body !== null && body.task && body.task.businessStatus === 'IN_PROGRESS',
  });
}

export function handleSummary(data) {
  return {
    '/results/seed-summary.json': compactSummary(data, { profile: 'registry/ingress', tasks: TASKS, vus: VUS, runId: RUN_ID }),
    stdout: `\nseed: iterations=${data.metrics.iterations.values.count}, failed=${data.metrics.http_req_failed.values.rate}\n`,
  };
}
