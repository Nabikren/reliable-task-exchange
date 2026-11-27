/**
 * Типизированный HTTP-клиент backend. Различает три класса исходов, которые UI обязан показывать по-разному:
 *
 * - `http` — сервер ответил (есть status, code, detail, field violations); 401 и 403 — отдельные случаи;
 * - `network` / `timeout` — ответ не получен: для изменяющих запросов исход неизвестен;
 * - `aborted` — запрос отменён самим UI (размонтирование, устаревший запрос).
 *
 * Учётные данные передаются только в заголовке `Authorization` и никогда не попадают в текст ошибки.
 */

export interface FieldViolation {
  field: string;
  code: string;
  message?: string;
}

export type ApiErrorKind = 'http' | 'network' | 'timeout' | 'aborted';

export class ApiError extends Error {
  readonly kind: ApiErrorKind;
  readonly status: number | null;
  readonly code: string | null;
  readonly detail: string | null;
  readonly violations: FieldViolation[];

  constructor(init: {
    kind: ApiErrorKind;
    status?: number | null;
    code?: string | null;
    detail?: string | null;
    violations?: FieldViolation[];
  }) {
    super(init.kind === 'http' ? `HTTP ${init.status ?? '?'} ${init.code ?? ''}`.trim() : init.kind);
    this.name = 'ApiError';
    this.kind = init.kind;
    this.status = init.status ?? null;
    this.code = init.code ?? null;
    this.detail = init.detail ?? null;
    this.violations = init.violations ?? [];
  }

  /** Ответ не получен (или получен ответ прокси о недоступности upstream): изменение могло произойти. */
  get outcomeUnknown(): boolean {
    if (this.kind === 'network' || this.kind === 'timeout') return true;
    return this.kind === 'http' && (this.status === 502 || this.status === 503 || this.status === 504);
  }
}

export interface ApiResponse<T> {
  status: number;
  data: T;
  headers: Headers;
}

export interface RequestOptions {
  method?: 'GET' | 'POST';
  body?: unknown;
  headers?: Record<string, string>;
  signal?: AbortSignal;
  timeoutMs?: number;
  /** Публичный запрос: без заголовка Authorization и без реакции на 401. */
  anonymous?: boolean;
  /** Явный Authorization (вход: проверка введённых учётных данных до сохранения сессии). */
  authorization?: string;
}

export interface ClientDeps {
  baseUrl: string;
  getAuthorization: () => string | null;
  /** Вызывается при 401 на аутентифицированный запрос: локальная сессия больше не действительна. */
  onUnauthorized: (usedAuthorization: string) => void;
  defaultTimeoutMs?: number;
}

export const DEFAULT_TIMEOUT_MS = 15000;

/** Basic-заголовок из логина и пароля (UTF-8). Значение держится только в памяти вкладки. */
export function basicAuthorization(username: string, password: string): string {
  const bytes = new TextEncoder().encode(`${username}:${password}`);
  let binary = '';
  bytes.forEach((b) => {
    binary += String.fromCharCode(b);
  });
  return `Basic ${btoa(binary)}`;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function parseViolations(value: unknown): FieldViolation[] {
  if (!Array.isArray(value)) return [];
  return value.filter(isRecord).flatMap((v) =>
    typeof v.field === 'string' && typeof v.code === 'string'
      ? [{ field: v.field, code: v.code, ...(typeof v.message === 'string' ? { message: v.message } : {}) }]
      : [],
  );
}

async function readBody(response: Response): Promise<unknown> {
  const text = await response.text();
  if (text === '') return null;
  try {
    return JSON.parse(text) as unknown;
  } catch {
    return undefined; // не JSON (например, страница ошибки прокси)
  }
}

/**
 * Ожидание promise, прерываемое сигналом. Браузерный fetch сам обрывает поток по сигналу, но ждать этого не
 * обязательно: deadline соблюдается даже для источника, который сигнал игнорирует.
 */
export function untilAborted<T>(promise: Promise<T>, signal: AbortSignal): Promise<T> {
  if (signal.aborted) {
    promise.catch(() => undefined);
    return Promise.reject(new DOMException('Aborted', 'AbortError'));
  }
  return new Promise<T>((resolve, reject) => {
    const onAbort = () => reject(new DOMException('Aborted', 'AbortError'));
    signal.addEventListener('abort', onAbort, { once: true });
    promise.then(
      (value) => {
        signal.removeEventListener('abort', onAbort);
        resolve(value);
      },
      (error: unknown) => {
        signal.removeEventListener('abort', onAbort);
        reject(error);
      },
    );
  });
}

/** Прекратить чтение потока тела; заблокированный или уже закрытый поток игнорируется. */
export function cancelBody(response: Response): void {
  try {
    void response.body?.cancel().catch(() => undefined);
  } catch {
    // поток уже заблокирован читателем — его оборвёт отмена fetch
  }
}

export class ApiClient {
  private readonly deps: ClientDeps;

  constructor(deps: ClientDeps) {
    this.deps = deps;
  }

  async request<T>(path: string, options: RequestOptions = {}): Promise<ApiResponse<T>> {
    // Один deadline на весь обмен: соединение, заголовки и полное чтение тела. Timer и слушатель внешней отмены
    // снимаются ровно один раз — в finally после чтения тела (или ошибки), а не после получения заголовков.
    const controller = new AbortController();
    const timeoutMs = options.timeoutMs ?? this.deps.defaultTimeoutMs ?? DEFAULT_TIMEOUT_MS;
    let timedOut = false;
    const timer = setTimeout(() => {
      timedOut = true;
      controller.abort();
    }, timeoutMs);
    const external = options.signal;
    const onExternalAbort = () => controller.abort();
    if (external) {
      if (external.aborted) controller.abort();
      else external.addEventListener('abort', onExternalAbort, { once: true });
    }
    const failure = (status?: number) =>
      new ApiError({
        kind: timedOut ? 'timeout' : external?.aborted ? 'aborted' : 'network',
        ...(status !== undefined ? { status } : {}),
      });

    const headers: Record<string, string> = { Accept: 'application/json, application/problem+json', ...options.headers };
    const authorization = options.authorization ?? (options.anonymous ? null : this.deps.getAuthorization());
    if (authorization) headers.Authorization = authorization;
    if (options.body !== undefined) headers['Content-Type'] = 'application/json';

    try {
      let response: Response;
      try {
        response = await untilAborted(
          fetch(`${this.deps.baseUrl}${path}`, {
            method: options.method ?? 'GET',
            headers,
            ...(options.body !== undefined ? { body: JSON.stringify(options.body) } : {}),
            signal: controller.signal,
            credentials: 'omit',
            cache: 'no-store',
          }),
          controller.signal,
        );
      } catch {
        throw failure();
      }

      let body: unknown;
      try {
        body = await untilAborted(readBody(response), controller.signal);
      } catch {
        // Тело зависло или оборвалось после заголовков: поток отменяется; для изменяющих запросов исход неизвестен.
        cancelBody(response);
        throw failure(response.status);
      }
      return this.interpret<T>(response, body, authorization, options);
    } finally {
      clearTimeout(timer);
      external?.removeEventListener('abort', onExternalAbort);
    }
  }

  private interpret<T>(
    response: Response,
    body: unknown,
    authorization: string | null,
    options: RequestOptions,
  ): ApiResponse<T> {
    if (!response.ok) {
      const problem = isRecord(body) ? body : {};
      if (response.status === 401 && authorization && options.authorization === undefined) {
        this.deps.onUnauthorized(authorization);
      }
      throw new ApiError({
        kind: 'http',
        status: response.status,
        code: typeof problem.code === 'string' ? problem.code : null,
        detail: typeof problem.detail === 'string' ? problem.detail : null,
        violations: parseViolations(problem.errors),
      });
    }
    if (body === undefined) {
      throw new ApiError({ kind: 'http', status: response.status, code: 'UNPARSEABLE_RESPONSE' });
    }
    return { status: response.status, data: body as T, headers: response.headers };
  }
}
