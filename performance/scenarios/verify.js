// Проверка реестра после seed (и после перезапуска backend): постранично читает весь реестр оператора через API и
// считает totalItems, различные taskId и businessKey, задания текущего прогона и распределение бизнес-статусов.
// Один VU, одна итерация; результат — gauge-метрики с порогами в summary.
import http from 'k6/http';
import { check } from 'k6';
import { Gauge } from 'k6/metrics';
import { BASE_URL, compactSummary, headers, json } from './common.js';

const EXPECTED = Number(__ENV.EXPECTED || 5000);
const RUN_ID = __ENV.RUN_ID || '';
const LABEL = __ENV.LABEL || 'verify';

const totalItems = new Gauge('registry_total_items');
const distinctTasks = new Gauge('registry_distinct_task_ids');
const distinctKeys = new Gauge('registry_distinct_business_keys');
const runTasks = new Gauge('registry_run_tasks');
const pageErrors = new Gauge('registry_page_errors');
const statusGauges = {
  IN_PROGRESS: new Gauge('registry_status_in_progress'),
  ACTION_REQUIRED: new Gauge('registry_status_action_required'),
  COMPLETED: new Gauge('registry_status_completed'),
  CLOSED_WITHOUT_RESULT: new Gauge('registry_status_closed_without_result'),
};

export const options = {
  scenarios: { verify: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: '5m' } },
  thresholds: {
    registry_total_items: [`value==${EXPECTED}`],
    registry_distinct_task_ids: [`value==${EXPECTED}`],
    registry_distinct_business_keys: [`value==${EXPECTED}`],
    registry_run_tasks: [`value==${EXPECTED}`],
    registry_page_errors: ['value==0'],
    http_req_failed: ['rate==0'],
  },
};

export default function () {
  const tasks = new Set();
  const keys = new Set();
  const statuses = {};
  let total = -1;
  let errors = 0;
  let run = 0;
  for (let page = 0; total < 0 || page * 100 < total; page++) {
    const res = http.get(
      `${BASE_URL}/api/operator/tasks?page=${page}&size=100`,
      Object.assign(headers('operator'), { tags: { name: 'operator_tasks_page' } }),
    );
    const body = json(res);
    if (res.status !== 200 || body === null || !Array.isArray(body.items)) {
      errors++;
      break;
    }
    total = body.totalItems;
    for (const t of body.items) {
      tasks.add(t.taskId);
      keys.add(t.businessKey);
      statuses[t.businessStatus] = (statuses[t.businessStatus] || 0) + 1;
      if (RUN_ID && typeof t.title === 'string' && t.title.startsWith(`Нагрузка ${RUN_ID} №`)) run++;
    }
    if (body.items.length === 0) break;
  }
  totalItems.add(total);
  distinctTasks.add(tasks.size);
  distinctKeys.add(keys.size);
  runTasks.add(run);
  pageErrors.add(errors);
  for (const [status, gauge] of Object.entries(statusGauges)) gauge.add(statuses[status] || 0);
  check(null, {
    [`${LABEL}: totalItems == ${EXPECTED}`]: () => total === EXPECTED,
    [`${LABEL}: ${EXPECTED} различных taskId`]: () => tasks.size === EXPECTED,
    [`${LABEL}: ${EXPECTED} различных businessKey`]: () => keys.size === EXPECTED,
  });
}

export function handleSummary(data) {
  const v = (name) => (data.metrics[name] ? data.metrics[name].values.value : null);
  return {
    [`/results/${LABEL}-summary.json`]: compactSummary(data, { label: LABEL, expected: EXPECTED, runId: RUN_ID }),
    stdout:
      `\n${LABEL}: total=${v('registry_total_items')} distinctTaskIds=${v('registry_distinct_task_ids')} ` +
      `distinctBusinessKeys=${v('registry_distinct_business_keys')} runTasks=${v('registry_run_tasks')} ` +
      `IN_PROGRESS=${v('registry_status_in_progress')} COMPLETED=${v('registry_status_completed')} ` +
      `ACTION_REQUIRED=${v('registry_status_action_required')}\n`,
  };
}
