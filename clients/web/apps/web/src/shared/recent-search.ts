import { useSyncExternalStore } from 'react';

const storageKey = 'hp-last-search';
const listeners = new Set<() => void>();
let generation = 0;

function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}

function changed() {
  for (const listener of listeners) listener();
}

export function forgetLastSearch() {
  generation++;
  try { sessionStorage.removeItem(storageKey); } catch { /* The session store is optional. */ }
  changed();
}

// Older aggregate entries cannot establish which sources the user chose.
// Never substitute every enabled source when a selection has gone missing.
function lastSearchHref() {
  try {
    const value = JSON.parse(sessionStorage.getItem(storageKey) ?? 'null');
    if (typeof value?.q !== 'string' || !value.q.trim()) return;
    const params = new URLSearchParams({ q: value.q });
    if (typeof value.source === 'string' && value.source) params.set('source', value.source);
    else {
      if (!Array.isArray(value.sources) || !value.sources.length ||
          !value.sources.every((id: unknown) => typeof id === 'string' && id)) return;
      for (const id of value.sources) params.append('sources', id);
    }
    for (const key of ['scope', 'view', 'category', 'mediaKind', 'from', 'to', 'filters']) {
      if (typeof value[key] === 'string' && (key !== 'filters' || value.version === 2)) params.set(key, value[key]);
    }
    return '/search?' + params;
  } catch { return; }
}

export function useLastSearch(enabled: boolean) {
  return useSyncExternalStore(subscribe, enabled ? lastSearchHref : () => undefined);
}

export function rememberLastSearch(
  saved: Promise<boolean>,
  value: {
    q: string; scope: string; source: string; sources?: string[]; view?: string;
    category?: string; mediaKind?: string; from?: string; to?: string; filters?: string;
  },
) {
  const started = ++generation;
  void saved.then(allowed => {
    if (!allowed || generation !== started || (!value.source && !value.sources?.length)) return;
    try { sessionStorage.setItem(storageKey, JSON.stringify({ ...value, version: 2 })); }
    catch { return; }
    changed();
  });
}

for (const event of ['hp:session-rotated', 'hp:unauthorized', 'hp:app-locked']) {
  window.addEventListener(event, forgetLastSearch);
}
