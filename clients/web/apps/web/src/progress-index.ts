import { useCallback, useEffect, useRef, useSyncExternalStore } from 'react';
import { chapterIdentityKey, workIdentityKey } from '@hentai-park/domain-model';
import type { DomainEvent, HistoryEntry } from './api.js';
import type { ProgressState } from './native.js';

type Listener = () => void;
type HistoryRead = Promise<HistoryEntry[]>;
type Entry = ProgressState & { version?: number };
type Change = HistoryEntry & { version?: number };

function apply(map: Map<string, Entry>, item: Change, notify?: (key: string) => void) {
  const updatedAt = Date.parse(item.updatedAt ?? '') || 0;
  const work = workIdentityKey({source: item.source, id: item.workId});
  const chapter = item.chapterId ? chapterIdentityKey({
    source: item.source, workId: item.workId, chapterId: item.chapterId,
  }) : undefined;
  const previous = chapter ? map.get(chapter) : undefined;
  if (previous && (previous.updatedAt > updatedAt ||
      (previous.version !== undefined && item.version !== undefined && previous.version >= item.version))) return;
  const entry: Entry = {
    position: item.position ?? 0,
    duration: item.duration ?? previous?.duration,
    page: item.page ?? undefined,
    pageCount: item.pageCount ?? undefined,
    version: item.version,
    updatedAt,
  };
  if (chapter) {
    map.set(chapter, entry);
    notify?.(chapter);
  }
  if ((map.get(work)?.updatedAt ?? 0) <= updatedAt) {
    map.set(work, entry);
    notify?.(work);
  }
}

// Snapshot reads may span multiple pages. Replay commits received during the read before publishing it.
export class ProgressIndex {
  private entries = new Map<string, Entry>();
  private listeners = new Map<string, Set<Listener>>();
  private readonly seen = new Set<string>();
  private pending?: Change[];

  private readonly readers = new Set<(read?: HistoryRead) => void>();

  onRead(listener: (read?: HistoryRead) => void) {
    this.readers.add(listener);
    return () => { this.readers.delete(listener); };
  }

  // Offer the same unfiltered request to visible shelves. The index itself
  // never retains a second copy of the entire history or its cover grants.
  shareRead(read?: HistoryRead) {
    for (const listener of this.readers) listener(read);
  }

  beginSnapshot() {
    const pending: Change[] = [];
    this.pending = pending;
    return (history?: HistoryEntry[]) => {
      if (this.pending !== pending) return;
      this.pending = undefined;
      if (!history) return;
      const entries = new Map<string, Entry>();
      for (const item of history) apply(entries, item);
      for (const item of pending) apply(entries, item);
      this.entries = entries;
      for (const key of this.listeners.keys()) this.notify(key);
    };
  }

  accept(event: DomainEvent) {
    if (event.eventType !== 'chapter.progressed') return false;
    const data = event.payload;
    // Manual read-state changes share the event type but do not replace the last position.
    if (!data || typeof data.source !== 'string' || typeof data.workId !== 'string' ||
        !('position' in data) || !('page' in data) || !Number.isFinite(Date.parse(event.createdAt ?? ''))) return false;
    if (event.eventId) {
      if (this.seen.has(event.eventId)) return true;
      this.seen.add(event.eventId);
      if (this.seen.size > 1024) this.seen.delete(this.seen.values().next().value!);
    }
    const change: Change = {
      source: data.source, workId: data.workId,
      chapterId: typeof data.chapterId === 'string' ? data.chapterId : undefined,
      position: typeof data.position === 'number' ? data.position : undefined,
      duration: typeof data.duration === 'number' ? data.duration : undefined,
      page: typeof data.page === 'number' ? data.page : undefined,
      pageCount: typeof data.pageCount === 'number' ? data.pageCount : undefined,
      version: event.aggregateVersion,
      updatedAt: event.createdAt,
    };
    this.pending?.push(change);
    let changed = false;
    apply(this.entries, change, key => { changed = true; this.notify(key); });
    if (changed) {
      this.shareRead(undefined);
      window.dispatchEvent(new CustomEvent('hp:progress', {detail: change}));
    }
    return true;
  }

  private notify(key: string) { this.listeners.get(key)?.forEach(listener => listener()); }

  get(key?: string) { return key ? this.entries.get(key) : undefined; }

  subscribe(key: string | undefined, listener: Listener) {
    if (!key) return () => {};
    const listeners = this.listeners.get(key) ?? new Set<Listener>();
    this.listeners.set(key, listeners);
    listeners.add(listener);
    return () => {
      listeners.delete(listener);
      if (!listeners.size) this.listeners.delete(key);
    };
  }
}

export const progressIndex = new ProgressIndex();

export function useHistoryRead(enabled: boolean) {
  const next = useRef<HistoryRead | undefined>(undefined);
  useEffect(() => {
    if (!enabled) return;
    const stop = progressIndex.onRead(read => { next.current = read; });
    return () => {
      stop();
      next.current = undefined;
    };
  }, [enabled]);
  return () => {
    const read = next.current;
    next.current = undefined;
    return read;
  };
}

export function useProgress(key?: string) {
  const subscribe = useCallback((listener: Listener) => progressIndex.subscribe(key, listener), [key]);
  return useSyncExternalStore(subscribe, () => progressIndex.get(key), () => undefined);
}
