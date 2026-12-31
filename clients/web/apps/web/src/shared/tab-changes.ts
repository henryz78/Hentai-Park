import { createContext, useLayoutEffect, useMemo, useState } from 'react';
import { BlockChanges } from './block-changes.js';
import { FavoriteChanges } from './favorite-changes.js';

function tabChanges(enabled: boolean) {
  return { favorites: new FavoriteChanges(enabled), blocks: new BlockChanges(enabled) };
}

export const TabChangesContext = createContext(tabChanges(false));

export function useTabChanges(privateMode: boolean, locked: boolean) {
  const [epoch, setEpoch] = useState(0);
  const changes = useMemo(() => tabChanges(!privateMode && !locked), [privateMode, locked, epoch]);
  useLayoutEffect(() => {
    changes.favorites.active = changes.blocks.active = !locked;
    const reset = () => { changes.favorites.active = changes.blocks.active = false; setEpoch(current => current + 1); };
    const onUpdate = (event: Event) => {
      const data = (event as CustomEvent<{ eventTypes?: string[]; path?: string; keys?: string[]; settingsRevision?: { from: number; to: number } }>).detail;
      if (data?.path === '/api/v1/settings' && data.keys && data.settingsRevision) {
        changes.blocks.settingsCommitted(data.keys, data.settingsRevision);
      }
      if (data?.eventTypes?.includes('backup.restored') || data?.path === '/api/v1/backup/import') reset();
    };
    const resetEvents = ['pagehide', 'hp:session-rotated', 'hp:unauthorized', 'hp:app-locked'];
    for (const event of resetEvents) window.addEventListener(event, reset);
    window.addEventListener('hp:committed', onUpdate);
    window.addEventListener('hp:server-update', onUpdate);
    return () => {
      changes.favorites.active = changes.blocks.active = false;
      for (const event of resetEvents) window.removeEventListener(event, reset);
      window.removeEventListener('hp:committed', onUpdate);
      window.removeEventListener('hp:server-update', onUpdate);
    };
  }, [changes, locked]);
  return { changes, epoch };
}
