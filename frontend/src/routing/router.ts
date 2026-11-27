import { useEffect, useState } from 'react';

/**
 * Минимальный hash-router: `#/operator/tasks/<id>` → ['operator', 'tasks', '<id>']. Hash не уходит на сервер,
 * поэтому deep-link и перезагрузка работают с любым статическим сервером (nginx отдаёт index.html).
 */
export function parseHash(hash: string): string[] {
  const path = hash.replace(/^#/, '').split('?')[0] ?? '';
  return path
    .split('/')
    .filter((s) => s !== '')
    .map((s) => {
      try {
        return decodeURIComponent(s);
      } catch {
        return s;
      }
    });
}

export function useRoute(): string[] {
  const [segments, setSegments] = useState(() => parseHash(window.location.hash));
  useEffect(() => {
    const onChange = () => setSegments(parseHash(window.location.hash));
    window.addEventListener('hashchange', onChange);
    return () => window.removeEventListener('hashchange', onChange);
  }, []);
  return segments;
}

export function href(...segments: string[]): string {
  return `#/${segments.map(encodeURIComponent).join('/')}`;
}

export function navigate(...segments: string[]): void {
  window.location.hash = href(...segments).slice(1);
}

/**
 * Заменить текущий маршрут без новой записи истории (например, после явного выхода «Назад» не возвращает на
 * адрес прошлого пользователя). replaceState не порождает hashchange, поэтому событие отправляется вручную.
 */
export function replaceRoute(...segments: string[]): void {
  const url = `${window.location.pathname}${window.location.search}${href(...segments)}`;
  window.history.replaceState(window.history.state, '', url);
  window.dispatchEvent(new HashChangeEvent('hashchange'));
}
