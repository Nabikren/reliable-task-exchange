import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { App } from './App';

const config = { backendBaseUrl: '/backend', emulatorBaseUrl: '/emulator' };

function stubHealth(backend: number, emulator: 'network-error' | number) {
  vi.stubGlobal(
    'fetch',
    vi.fn((url: string) => {
      if (url.startsWith('/backend')) {
        return Promise.resolve(
          new Response(JSON.stringify({ status: backend === 200 ? 'UP' : 'DOWN', checkedAt: null }), { status: backend }),
        );
      }
      if (emulator === 'network-error') return Promise.reject(new TypeError('Failed to fetch'));
      return Promise.resolve(new Response(JSON.stringify({ status: 'UP', checkedAt: null }), { status: emulator }));
    }),
  );
}

describe('App', () => {
  beforeEach(() => {
    window.location.hash = '';
  });

  async function settled() {
    await screen.findByRole('status', { name: /^Внутренний сервис: (?!Проверка)/ });
    await screen.findByRole('status', { name: /^Внешняя система \(эмулятор\): (?!Проверка)/ });
  }

  it('показывает русский стартовый экран и навигацию', async () => {
    stubHealth(200, 200);
    render(<App config={config} />);
    await settled();
    expect(screen.getByRole('heading', { name: 'Добро пожаловать' })).toBeInTheDocument();
    const nav = screen.getByRole('navigation', { name: 'Основная навигация' });
    expect(within(nav).getByRole('link', { name: 'Мои задания' })).toBeInTheDocument();
    expect(within(nav).getByRole('link', { name: 'Оператор' })).toBeInTheDocument();
  });

  it('отображает health backend и эмулятора по ответам API', async () => {
    stubHealth(200, 'network-error');
    render(<App config={config} />);
    expect(await screen.findByRole('status', { name: 'Внутренний сервис: Работает' })).toBeInTheDocument();
    expect(await screen.findByRole('status', { name: 'Внешняя система (эмулятор): Нет связи' })).toBeInTheDocument();
  });

  it('переключает разделы без фиктивных данных', async () => {
    stubHealth(503, 200);
    render(<App config={config} />);
    await settled();
    await userEvent.click(screen.getByRole('link', { name: 'Оператор' }));
    expect(await screen.findByRole('heading', { name: 'Оператор' })).toBeInTheDocument();
    expect(screen.queryByRole('table')).not.toBeInTheDocument();
    expect(screen.getByRole('status', { name: 'Внутренний сервис: Неисправен' })).toBeInTheDocument();
  });
});
