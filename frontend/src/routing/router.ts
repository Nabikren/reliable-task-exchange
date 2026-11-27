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
