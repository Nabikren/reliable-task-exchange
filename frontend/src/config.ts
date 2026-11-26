export interface AppConfig {
  backendBaseUrl: string;
  emulatorBaseUrl: string;
}

function normalize(value: string | undefined, fallback: string): string {
  const trimmed = (value ?? '').trim();
  return (trimmed === '' ? fallback : trimmed).replace(/\/+$/, '');
}

export function readConfig(env: ImportMetaEnv = import.meta.env): AppConfig {
  return {
    backendBaseUrl: normalize(env.VITE_BACKEND_BASE_URL, '/backend'),
    emulatorBaseUrl: normalize(env.VITE_EMULATOR_BASE_URL, '/emulator'),
  };
}
