import { ApiError } from '../api/client';
import { API_ERROR_LABELS, FIELD_VIOLATION_LABELS, label } from './labels';

/** Человекочитаемое описание ошибки. 401/403 и отсутствие ответа никогда не сливаются в «ошибку сети». */
export function describeError(error: unknown): string {
  if (!(error instanceof ApiError)) return 'Непредвиденная ошибка интерфейса';
  switch (error.kind) {
    case 'timeout':
      return 'Сервер не ответил вовремя';
    case 'network':
      return 'Нет связи с сервером';
    case 'aborted':
      return 'Запрос отменён';
    case 'http':
      break;
  }
  if (error.status === 401) return 'Сервер не принял учётные данные (401)';
  if (error.status === 403) return 'Недостаточно прав для этого действия (403)';
  if (error.status === 502 || error.status === 503 || error.status === 504) {
    return `Сервер временно недоступен (${error.status})`;
  }
  if (error.code && error.code !== 'REQUEST_FAILED') {
    return `${label(API_ERROR_LABELS, error.code)} (${error.status ?? '—'})`;
  }
  return `Запрос не выполнен (${error.status ?? '—'})`;
}

/** Ошибки полей из problem+json по имени поля (title, description, reason). */
export function fieldErrors(error: unknown): Record<string, string> {
  if (!(error instanceof ApiError)) return {};
  const out: Record<string, string> = {};
  for (const v of error.violations) {
    if (!(v.field in out)) out[v.field] = FIELD_VIOLATION_LABELS[v.code] ?? `Неверное значение (${v.code})`;
  }
  return out;
}
