// Профиль чтения: 20 одновременных пользователей (без пауз между запросами — верхняя оценка нагрузки) читают
// реальные реестры и карточки инициатора и оператора. ID берутся из всего реестра (setup), а не один «горячий».
// Короткий warm-up исключён из порогов: пороги считаются только по фазе main.
import http from 'k6/http';
import { check } from 'k6';
import { BASE_URL, compactSummary, headers, json } from './common.js';

const VUS = Number(__ENV.VUS || 20);
const WARMUP = __ENV.WARMUP || '20s';
const DURATION = __ENV.DURATION || '150s';
const EXPECTED = Number(__ENV.EXPECTED || 5000);
const ENDPOINTS = [
  'initiator_list',
  'initiator_detail',
  'initiator_completed',
  'operator_list',
  'operator_detail',
  'operator_incidents',
];

// Пороги зафиксированы до первого прогона (acceptance локального стенда, не production SLO).
const thresholds = {
  'http_req_failed{phase:main}': ['rate<0.001'],
  'checks{phase:main}': ['rate>0.999'],
  'http_reqs{phase:main}': ['rate>=100'],
};
for (const e of ENDPOINTS) thresholds[`http_req_duration{phase:main,endpoint:${e}}`] = ['p(95)<300', 'p(99)<800'];

export const options = {
  scenarios: {
    warmup: { executor: 'constant-vus', vus: VUS, duration: WARMUP, tags: { phase: 'warmup' } },
    main: { executor: 'constant-vus', vus: VUS, duration: DURATION, startTime: WARMUP, tags: { phase: 'main' } },
  },
  thresholds,
  summaryTrendStats: ['min', 'avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  setupTimeout: '2m',
};

function pages(path, role) {
  const res = http.get(`${BASE_URL}${path}`, Object.assign(headers(role), { tags: { phase: 'setup', name: 'setup' } }));
  return json(res);
}

export function setup() {
  const ids = [];
  let total = -1;
  for (let page = 0; total < 0 || page * 100 < total; page++) {
    const body = pages(`/api/operator/tasks?page=${page}&size=100`, 'operator');
    if (!body || !Array.isArray(body.items) || body.items.length === 0) break;
    total = body.totalItems;
    for (const t of body.items) ids.push(t.taskId);
  }
  const completed = pages('/api/initiator/reports/completed?page=0&size=20', 'initiator');
  const incidents = pages('/api/operator/incidents?page=0&size=20', 'operator');
  if (ids.length !== EXPECTED) throw new Error(`setup: ожидалось ${EXPECTED} заданий, получено ${ids.length}`);
  return {
    ids,
    completedPages: completed ? completed.totalPages : 1,
    completedTotal: completed ? completed.totalItems : 0,
    incidentPages: incidents ? incidents.totalPages : 1,
    incidentTotal: incidents ? incidents.totalItems : 0,
  };
}

const pick = (n) => Math.floor(Math.random() * Math.max(1, n));
const listPages = Math.ceil(EXPECTED / 20);

export default function (data) {
  const endpoint = ENDPOINTS[pick(ENDPOINTS.length)];
  const id = data.ids[pick(data.ids.length)];
  // name группирует URL с разными ID/страницами в одну серию метрик (без высокой кардинальности).
  const tag = { tags: { endpoint, name: endpoint } };
  let res;
  let body;
  switch (endpoint) {
    case 'initiator_list':
      res = http.get(`${BASE_URL}/api/initiator/tasks?page=${pick(listPages)}&size=20`, Object.assign(headers('initiator'), tag));
      body = json(res);
      check(res, {
        'initiator_list: 200': (r) => r.status === 200,
        'initiator_list: totalItems и 20 строк': () => body !== null && body.totalItems === EXPECTED && body.items.length === 20,
      });
      break;
    case 'initiator_detail':
      res = http.get(`${BASE_URL}/api/initiator/tasks/${id}`, Object.assign(headers('initiator'), tag));
      body = json(res);
      check(res, {
        'initiator_detail: 200': (r) => r.status === 200,
        'initiator_detail: тот же taskId и бизнес-статус': () => body !== null && body.taskId === id && typeof body.businessStatus === 'string',
      });
      break;
    case 'initiator_completed':
      res = http.get(
        `${BASE_URL}/api/initiator/reports/completed?page=${pick(data.completedPages)}&size=20`,
        Object.assign(headers('initiator'), tag),
      );
      body = json(res);
      check(res, {
        'initiator_completed: 200': (r) => r.status === 200,
        'initiator_completed: totalItems как при setup': () => body !== null && body.totalItems === data.completedTotal && Array.isArray(body.items),
      });
      break;
    case 'operator_list':
      res = http.get(`${BASE_URL}/api/operator/tasks?page=${pick(listPages)}&size=20`, Object.assign(headers('operator'), tag));
      body = json(res);
      check(res, {
        'operator_list: 200': (r) => r.status === 200,
        'operator_list: totalItems и 20 строк': () => body !== null && body.totalItems === EXPECTED && body.items.length === 20,
      });
      break;
    case 'operator_detail':
      res = http.get(`${BASE_URL}/api/operator/tasks/${id}`, Object.assign(headers('operator'), tag));
      body = json(res);
      check(res, {
        'operator_detail: 200': (r) => r.status === 200,
        'operator_detail: задание и доставка': () => body !== null && body.task && body.task.taskId === id && body.delivery !== undefined,
      });
      break;
    default:
      res = http.get(
        `${BASE_URL}/api/operator/incidents?page=${pick(data.incidentPages)}&size=20`,
        Object.assign(headers('operator'), tag),
      );
      body = json(res);
      check(res, {
        'operator_incidents: 200': (r) => r.status === 200,
        'operator_incidents: totalItems как при setup': () => body !== null && body.totalItems === data.incidentTotal && Array.isArray(body.items),
      });
  }
}

export function handleSummary(data) {
  return {
    '/results/read-summary.json': compactSummary(data, { profile: 'read', vus: VUS, warmup: WARMUP, duration: DURATION, expected: EXPECTED }),
    stdout: `\nread: http_reqs=${data.metrics.http_reqs.values.count}\n`,
  };
}
