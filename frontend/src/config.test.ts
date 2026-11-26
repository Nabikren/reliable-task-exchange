import { readConfig } from './config';

describe('readConfig', () => {
  it('использует относительные пути прокси по умолчанию', () => {
    expect(readConfig({} as ImportMetaEnv)).toEqual({ backendBaseUrl: '/backend', emulatorBaseUrl: '/emulator' });
  });

  it('берёт URL из окружения и убирает завершающий слэш', () => {
    const env = { VITE_BACKEND_BASE_URL: 'http://localhost:8080/', VITE_EMULATOR_BASE_URL: ' http://e:8081 ' };
    expect(readConfig(env as ImportMetaEnv)).toEqual({
      backendBaseUrl: 'http://localhost:8080',
      emulatorBaseUrl: 'http://e:8081',
    });
  });
});
