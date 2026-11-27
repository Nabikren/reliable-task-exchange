import { createContext, useCallback, useContext, useMemo, useRef, useState, type ReactNode } from 'react';
import { ApiClient, ApiError, basicAuthorization } from '../api/client';
import { backendApi, type BackendApi } from '../api/endpoints';
import { ROLES, type Role } from '../api/types';
import { replaceRoute } from '../routing/router';

/**
 * Состояние входа. Логин, пароль и Basic-заголовок живут только в памяти этой вкладки React (state/ref):
 * ни localStorage, ни sessionStorage, ни cookies, ни URL. После перезагрузки страницы нужен повторный вход.
 */
export interface Session {
  username: string;
  roles: Role[];
}

export type LoginFailure = 'INVALID_CREDENTIALS' | 'NO_SUPPORTED_ROLE' | 'FORBIDDEN' | 'UNAVAILABLE';

export class LoginError extends Error {
  readonly reason: LoginFailure;
  override readonly cause: unknown;

  constructor(reason: LoginFailure, cause?: unknown) {
    super(reason);
    this.reason = reason;
    this.cause = cause;
  }
}

interface AuthValue {
  session: Session | null;
  /** Сообщение для экрана входа: выход, истечение сеанса. */
  notice: string | null;
  api: BackendApi;
  login: (username: string, password: string) => Promise<Session>;
  logout: () => void;
  /**
   * Как закончился предыдущий сеанс этой вкладки: явный выход ('logout') или отказ сервера ('expired').
   * После явного выхода следующий вход начинается со стартового раздела роли; после истечения — с того же адреса.
   */
  lastEnd: 'logout' | 'expired' | null;
  hasRole: (role: Role) => boolean;
}

const AuthContext = createContext<AuthValue | null>(null);

export const SESSION_EXPIRED_NOTICE =
  'Сеанс завершён: сервер больше не принимает учётные данные. Войдите снова.';
export const LOGGED_OUT_NOTICE = 'Вы вышли из системы. Учётные данные удалены из памяти вкладки.';

export function AuthProvider({ backendBaseUrl, children }: { backendBaseUrl: string; children: ReactNode }) {
  const authorizationRef = useRef<string | null>(null);
  const [session, setSession] = useState<Session | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [lastEnd, setLastEnd] = useState<'logout' | 'expired' | null>(null);

  const api = useMemo(
    () =>
      backendApi(
        new ApiClient({
          baseUrl: backendBaseUrl,
          getAuthorization: () => authorizationRef.current,
          onUnauthorized: (used) => {
            // Поздний 401 от предыдущего сеанса не должен завершать новый.
            if (authorizationRef.current !== used) return;
            authorizationRef.current = null;
            setSession(null);
            setLastEnd('expired');
            setNotice(SESSION_EXPIRED_NOTICE);
          },
        }),
      ),
    [backendBaseUrl],
  );

  const login = useCallback(
    async (username: string, password: string) => {
      const authorization = basicAuthorization(username, password);
      let roles: Role[];
      let name: string;
      try {
        const { data } = await api.me(authorization);
        roles = ROLES.filter((r) => data.roles.includes(r));
        name = data.username;
      } catch (error) {
        if (error instanceof ApiError && error.kind === 'http' && error.status === 401) {
          throw new LoginError('INVALID_CREDENTIALS', error);
        }
        if (error instanceof ApiError && error.kind === 'http' && error.status === 403) {
          throw new LoginError('FORBIDDEN', error);
        }
        throw new LoginError('UNAVAILABLE', error);
      }
      if (roles.length === 0) throw new LoginError('NO_SUPPORTED_ROLE');
      authorizationRef.current = authorization;
      const next = { username: name, roles };
      setSession(next);
      setNotice(null);
      return next;
    },
    [api],
  );

  const logout = useCallback(() => {
    authorizationRef.current = null;
    setSession(null);
    setLastEnd('logout');
    setNotice(LOGGED_OUT_NOTICE);
    // Маршрут прошлого пользователя не переживает выход: нейтральный адрес вместо текущей записи истории.
    replaceRoute();
  }, []);

  const value = useMemo<AuthValue>(
    () => ({
      session,
      notice,
      api,
      login,
      logout,
      lastEnd,
      hasRole: (role) => session?.roles.includes(role) ?? false,
    }),
    [session, notice, api, login, logout, lastEnd],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthValue {
  const value = useContext(AuthContext);
  if (!value) throw new Error('useAuth вне AuthProvider');
  return value;
}

/** API только для экранов после входа. */
export function useApi(): BackendApi {
  return useAuth().api;
}
