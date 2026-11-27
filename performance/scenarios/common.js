// Общие настройки k6-сценариев. Учётные данные — публичные демо-пользователи локального стенда (как в README),
// не секреты. В логи и summary не попадают ни заголовок Authorization, ни тела ответов.
import encoding from 'k6/encoding';

export const BASE_URL = __ENV.BASE_URL || 'http://backend:8080';

function basic(user, password) {
  return `Basic ${encoding.b64encode(`${user}:${password}`)}`;
}

export const AUTH = {
  initiator: basic(__ENV.INITIATOR_USER || 'initiator', __ENV.INITIATOR_PASSWORD || 'initiator-demo'),
  operator: basic(__ENV.OPERATOR_USER || 'operator', __ENV.OPERATOR_PASSWORD || 'operator-demo'),
};

export function headers(role, extra = {}) {
  return { headers: { Authorization: AUTH[role], Accept: 'application/json', ...extra } };
}

/** Безопасный разбор JSON: ошибка разбора считается проваленной проверкой, а не исключением сценария. */
export function json(res) {
  try {
    return res.json();
  } catch (e) {
    return null;
  }
}

/** Краткая сводка без тел запросов: метрики, пороги и проверки. */
export function compactSummary(data, extra = {}) {
  const metrics = {};
  for (const [name, m] of Object.entries(data.metrics)) {
    metrics[name] = { type: m.type, values: m.values, thresholds: m.thresholds };
  }
  return JSON.stringify({ state: data.state, options: data.options, metrics, root_group: data.root_group, ...extra }, null, 2);
}
