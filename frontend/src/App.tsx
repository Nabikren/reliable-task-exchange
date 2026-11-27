import { useEffect, useRef, type ReactNode } from 'react';
import type { Role } from './api/types';
import { AuthProvider, useAuth, type Session } from './auth/AuthContext';
import { HealthIndicator } from './components/HealthIndicator';
import { readConfig, type AppConfig } from './config';
import { ROLE_LABELS, label } from './i18n/labels';
import { Login } from './pages/Login';
import { CompletedReport } from './pages/initiator/CompletedReport';
import { CreateTask } from './pages/initiator/CreateTask';
import { MyTasks } from './pages/initiator/MyTasks';
import { TaskDetail } from './pages/initiator/TaskDetail';
import { AllTasks, IncidentQueue, Receipts } from './pages/operator/Lists';
import { OperatorTaskDetail } from './pages/operator/OperatorTaskDetail';
import { href, replaceRoute, useRoute } from './routing/router';
import { useServiceHealth } from './useServiceHealth';

interface NavItem {
  path: string[];
  label: string;
  /** Раздел активен для маршрутов с этим префиксом. */
  match: (route: string[]) => boolean;
}

const NAV: Record<Role, NavItem[]> = {
  INITIATOR: [
    { path: ['tasks'], label: 'Мои задания', match: (r) => r[0] === 'tasks' && r[1] !== 'new' },
    { path: ['tasks', 'new'], label: 'Создать задание', match: (r) => r[0] === 'tasks' && r[1] === 'new' },
    { path: ['report'], label: 'Отчёт выполненных', match: (r) => r[0] === 'report' },
  ],
  OPERATOR: [
    { path: ['operator', 'incidents'], label: 'Очередь проблем', match: (r) => r[0] === 'operator' && r[1] === 'incidents' },
    { path: ['operator', 'tasks'], label: 'Все задания', match: (r) => r[0] === 'operator' && r[1] === 'tasks' },
    { path: ['operator', 'receipts'], label: 'Журнал результатов', match: (r) => r[0] === 'operator' && r[1] === 'receipts' },
  ],
};

const DEFAULT_ROUTE: Record<Role, string[]> = {
  INITIATOR: ['tasks'],
  OPERATOR: ['operator', 'incidents'],
};

function Message({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section className="page" aria-labelledby="page-title">
      <h1 id="page-title" tabIndex={-1}>
        {title}
      </h1>
      {children}
    </section>
  );
}

function routeRole(route: string[]): Role | null {
  if (route[0] === 'operator') return 'OPERATOR';
  if (route[0] === 'tasks' || route[0] === 'report') return 'INITIATOR';
  return null;
}

/** Страница по маршруту. Роль проверяет сервер; UI лишь не показывает чужие разделы. */
function Routed({ route, roles }: { route: string[]; roles: Role[] }) {
  const needed = routeRole(route);
  if (needed && !roles.includes(needed)) {
    return (
      <Message title="Раздел недоступен">
        <p>Этот раздел предназначен для роли «{label(ROLE_LABELS, needed)}». У вашей учётной записи такой роли нет.</p>
      </Message>
    );
  }
  const [a, b, c] = route;
  if (a === 'tasks' && b === undefined) return <MyTasks />;
  if (a === 'tasks' && b === 'new' && c === undefined) return <CreateTask />;
  if (a === 'tasks' && b && c === undefined) return <TaskDetail key={b} taskId={b} />;
  if (a === 'report' && b === undefined) return <CompletedReport />;
  if (a === 'operator' && b === 'incidents' && c === undefined) return <IncidentQueue />;
  if (a === 'operator' && b === 'tasks' && c === undefined) return <AllTasks />;
  if (a === 'operator' && b === 'tasks' && c && route[3] === undefined) return <OperatorTaskDetail key={c} taskId={c} />;
  if (a === 'operator' && b === 'receipts' && c === undefined) return <Receipts />;
  return (
    <Message title="Страница не найдена">
      <p>
        Такого раздела нет. <a href={href(...DEFAULT_ROUTE[roles[0] as Role])}>Перейти на главную</a>
      </p>
    </Message>
  );
}

function Shell({ config }: { config: AppConfig }) {
  const { session, logout, lastEnd } = useAuth();
  const route = useRoute();
  const backend = useServiceHealth(config.backendBaseUrl);
  const emulator = useServiceHealth(config.emulatorBaseUrl);
  const roles = session?.roles ?? [];
  const primary = roles[0];
  const routeKey = route.join('/');

  // После входа без конкретного адреса — стартовый раздел роли. Deep-link до первого входа и адрес при истечении
  // сеанса (401) сохраняются; после явного выхода следующий вход всегда начинается со стартового раздела роли,
  // даже если «Назад» вернул в адресную строку маршрут прошлого пользователя.
  const landed = useRef<Session | null>(null);
  useEffect(() => {
    if (!session || !primary) {
      landed.current = null;
      return;
    }
    if (landed.current === session) {
      if (route.length === 0) replaceRoute(...DEFAULT_ROUTE[primary]);
      return;
    }
    landed.current = session;
    if (route.length === 0 || lastEnd === 'logout') replaceRoute(...DEFAULT_ROUTE[primary]);
  }, [session, primary, route.length, lastEnd]);

  // Фокус на заголовок новой страницы — для клавиатуры и экранных дикторов.
  useEffect(() => {
    if (!session) return;
    const heading = document.querySelector<HTMLElement>('main h1');
    heading?.focus({ preventScroll: true });
  }, [routeKey, session]);

  return (
    <div className="layout">
      <a className="skip-link" href="#main" onClick={(e) => {
        e.preventDefault();
        document.getElementById('main')?.focus();
      }}>
        Перейти к содержимому
      </a>
      <header className="header">
        <div className="header__inner">
          <a className="brand" href={primary ? href(...DEFAULT_ROUTE[primary]) : '#/'}>
            Надёжный обмен заданиями
          </a>
          {session && (
            <nav aria-label="Основная навигация" className="nav">
              {roles.flatMap((role) =>
                NAV[role].map((item) => {
                  const active = item.match(route);
                  return (
                    <a
                      key={item.label}
                      href={href(...item.path)}
                      className={active ? 'nav-link nav-link--active' : 'nav-link'}
                      aria-current={active ? 'page' : undefined}
                    >
                      {item.label}
                    </a>
                  );
                }),
              )}
            </nav>
          )}
          {session && (
            <div className="user-box">
              <span className="user-box__name">
                {session.username}
                <span className="user-box__role">{roles.map((r) => label(ROLE_LABELS, r)).join(', ')}</span>
              </span>
              <button type="button" className="btn btn--secondary btn--sm" onClick={logout}>
                Выйти
              </button>
            </div>
          )}
        </div>
      </header>

      <aside className="status-bar" aria-label="Состояние сервисов">
        <HealthIndicator title="Внутренний сервис" state={backend.state} checkedAt={backend.checkedAt} />
        <HealthIndicator title="Внешняя система (эмулятор)" state={emulator.state} checkedAt={emulator.checkedAt} />
      </aside>

      <main className="content" id="main" tabIndex={-1}>
        {session ? <Routed route={route} roles={roles} /> : <Login />}
      </main>
    </div>
  );
}

export interface AppProps {
  config?: AppConfig;
}

export function App({ config = readConfig() }: AppProps) {
  return (
    <AuthProvider backendBaseUrl={config.backendBaseUrl}>
      <Shell config={config} />
    </AuthProvider>
  );
}
