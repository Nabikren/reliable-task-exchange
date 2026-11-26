import { useEffect, useState } from 'react';
import { HealthIndicator } from './components/HealthIndicator';
import { readConfig, type AppConfig } from './config';
import { Placeholder } from './pages/Placeholder';
import { useServiceHealth } from './useServiceHealth';

type Section = 'home' | 'tasks' | 'operator';

const NAV: ReadonlyArray<{ section: Exclude<Section, 'home'>; label: string }> = [
  { section: 'tasks', label: 'Мои задания' },
  { section: 'operator', label: 'Оператор' },
];

function sectionFromHash(hash: string): Section {
  if (hash === '#/tasks') return 'tasks';
  if (hash === '#/operator') return 'operator';
  return 'home';
}

export interface AppProps {
  config?: AppConfig;
}

export function App({ config = readConfig() }: AppProps) {
  const [section, setSection] = useState<Section>(() => sectionFromHash(window.location.hash));
  const backend = useServiceHealth(config.backendBaseUrl);
  const emulator = useServiceHealth(config.emulatorBaseUrl);

  useEffect(() => {
    const onHashChange = () => setSection(sectionFromHash(window.location.hash));
    window.addEventListener('hashchange', onHashChange);
    return () => window.removeEventListener('hashchange', onHashChange);
  }, []);

  return (
    <div className="layout">
      <header className="header">
        <a className="brand" href="#/">
          Надёжный обмен заданиями
        </a>
        <nav aria-label="Основная навигация">
          {NAV.map((item) => (
            <a
              key={item.section}
              href={`#/${item.section}`}
              className={section === item.section ? 'nav-link nav-link--active' : 'nav-link'}
              aria-current={section === item.section ? 'page' : undefined}
            >
              {item.label}
            </a>
          ))}
        </nav>
      </header>

      <aside className="status-bar" aria-label="Состояние сервисов">
        <HealthIndicator title="Внутренний сервис" state={backend.state} checkedAt={backend.checkedAt} />
        <HealthIndicator title="Внешняя система (эмулятор)" state={emulator.state} checkedAt={emulator.checkedAt} />
      </aside>

      <main className="content">
        {section === 'home' && (
          <section className="page" aria-labelledby="page-title">
            <h1 id="page-title">Добро пожаловать</h1>
            <p>
              Сервис принимает задания, надёжно передаёт их во внешнюю систему и показывает подтверждённый
              результат исполнения.
            </p>
            <p className="muted">Этап C01: каркас приложения. Бизнес-обмен будет добавлен следующими задачами.</p>
          </section>
        )}
        {section === 'tasks' && (
          <Placeholder title="Мои задания" description="Здесь инициатор будет создавать задания и видеть их статус." />
        )}
        {section === 'operator' && (
          <Placeholder
            title="Оператор"
            description="Здесь оператор интеграции будет разбирать проблемы доставки и сверять состояние систем."
          />
        )}
      </main>
    </div>
  );
}
