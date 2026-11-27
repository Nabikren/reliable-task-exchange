import react from '@vitejs/plugin-react';
import { defineConfig } from 'vitest/config';

// В dev-режиме Vite проксирует запросы так же, как nginx в контейнере.
const backendTarget = process.env.DEV_BACKEND_TARGET ?? 'http://localhost:8080';
const emulatorTarget = process.env.DEV_EMULATOR_TARGET ?? 'http://localhost:8081';

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/backend': { target: backendTarget, rewrite: (path) => path.replace(/^\/backend/, '') },
      '/emulator': { target: emulatorTarget, rewrite: (path) => path.replace(/^\/emulator/, '') },
    },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/setupTests.ts'],
    restoreMocks: true,
    unstubGlobals: true,
    include: ['src/**/*.test.{ts,tsx}'],
  },
});
