import { useEffect, useRef, useState, type FormEvent } from 'react';
import { LoginError, useAuth } from '../auth/AuthContext';
import { describeError } from '../i18n/errors';

/** Публичные учётки локального демо-стенда (миграция V1 backend, только при RTE_DEMO_USERS_ENABLED=true). */
const DEMO_ACCOUNTS = [
  { username: 'initiator', password: 'initiator-demo', caption: 'Инициатор' },
  { username: 'operator', password: 'operator-demo', caption: 'Оператор' },
] as const;

function loginMessage(error: unknown): string {
  if (error instanceof LoginError) {
    switch (error.reason) {
      case 'INVALID_CREDENTIALS':
        return 'Неверный логин или пароль.';
      case 'NO_SUPPORTED_ROLE':
        return 'У учётной записи нет роли инициатора или оператора.';
      case 'FORBIDDEN':
        return 'Учётной записи запрещён вход (403).';
      case 'UNAVAILABLE':
        return `Не удалось проверить вход: ${describeError(error.cause)}.`;
    }
  }
  return 'Не удалось войти.';
}

export function Login() {
  const { login, notice } = useAuth();
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const mounted = useRef(true);
  const headingRef = useRef<HTMLHeadingElement>(null);

  useEffect(() => {
    mounted.current = true;
    headingRef.current?.focus();
    return () => {
      mounted.current = false;
    };
  }, []);

  const onSubmit = async (event: FormEvent) => {
    event.preventDefault();
    if (busy) return;
    if (username.trim() === '' || password === '') {
      setError('Введите логин и пароль.');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      await login(username.trim(), password);
    } catch (e) {
      if (!mounted.current) return;
      setPassword('');
      setError(loginMessage(e));
    } finally {
      if (mounted.current) setBusy(false);
    }
  };

  return (
    <section className="login" aria-labelledby="login-title">
      <div className="card login__card">
        <h1 id="login-title" ref={headingRef} tabIndex={-1}>
          Вход
        </h1>
        <p className="muted">Роль определяет сервер после проверки логина и пароля.</p>
        {notice && (
          <p className="notice" role="status">
            {notice}
          </p>
        )}
        <form onSubmit={(e) => void onSubmit(e)} noValidate>
          <div className="field">
            <label htmlFor="login-username">Логин</label>
            <input
              id="login-username"
              name="username"
              autoComplete="username"
              value={username}
              onChange={(e) => setUsername(e.target.value)}
              disabled={busy}
            />
          </div>
          <div className="field">
            <label htmlFor="login-password">Пароль</label>
            <input
              id="login-password"
              name="password"
              type="password"
              autoComplete="current-password"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              disabled={busy}
            />
          </div>
          <div aria-live="assertive">
            {error && (
              <p className="form-error" role="alert">
                {error}
              </p>
            )}
          </div>
          <button type="submit" className="btn btn--primary btn--block" disabled={busy}>
            {busy ? 'Проверка…' : 'Войти'}
          </button>
        </form>

        <div className="demo-accounts">
          <h2>Демо-стенд</h2>
          <p className="muted">
            Кнопки только заполняют поля публичными учётными записями локального демо-стенда. В другой среде они не
            работают.
          </p>
          <div className="demo-accounts__buttons">
            {DEMO_ACCOUNTS.map((a) => (
              <button
                key={a.username}
                type="button"
                className="btn btn--secondary btn--sm"
                disabled={busy}
                onClick={() => {
                  setUsername(a.username);
                  setPassword(a.password);
                  setError(null);
                }}
              >
                Заполнить: {a.caption}
              </button>
            ))}
          </div>
        </div>
      </div>
    </section>
  );
}
