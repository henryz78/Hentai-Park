import { useEffect, useLayoutEffect, useMemo, useReducer, useRef } from 'react';
import { api, ApiError, expiredCursor, type ApiWork } from './api.js';
import { t } from './i18n.js';
import { computeBatchAspect } from './browse-ui.js';

type Page = Awaited<ReturnType<typeof api.works>>;
type Query = Parameters<typeof api.works>[0] & { source: string };
type Feed = {
  items: ApiWork[];
  sections: NonNullable<Page['sections']>;
  aspect?: number;
  cursor?: string | null;
  visited: Set<string>;
  seen: Set<string>;
  lastPage: number;
  cardPages: Map<string, number>;
  pageCursors: Map<number, string | undefined>;
  empty: number;
};

export function appendPage(previous: Feed | undefined, page: Page, cursor: string | undefined,
  matches: (work: ApiWork) => boolean, manual: boolean, number = (previous?.lastPage ?? 0) + 1): Feed {
  const cardPages = new Map(previous?.cardPages);
  const pageCursors = new Map(previous?.pageCursors).set(number, cursor);
  const visited = new Set(previous?.visited);
  if (cursor) visited.add(cursor);
  if (page.page.nextCursor && visited.has(page.page.nextCursor)) throw new Error(t('分页链接重复，请重试重新加载。'));
  const seen = new Set(previous?.seen);
  const visible: ApiWork[] = [];
  const accept = (work: ApiWork) => {
    const id = JSON.stringify([work.source, work.workId]);
    if (seen.has(id) || !matches(work)) return false;
    seen.add(id);
    cardPages.set(id, number);
    if (!work.blocked) visible.push(work);
    return true;
  };
  const sections = [...(previous?.sections ?? [])];
  for (const section of page.sections ?? []) {
    const items = section.items.filter(accept);
    if (!items.length) continue;
    const i = sections.findIndex(s => s.key === section.key);
    if (i < 0) sections.push({...section, items});
    else sections[i] = {...sections[i], items: [...sections[i].items, ...items]};
  }
  const items = [...(previous?.items ?? []), ...page.items.filter(accept)];
  return { items, sections, visited, seen, cardPages, pageCursors, lastPage: number, cursor: page.page.nextCursor,
    aspect: previous?.aspect ?? (visible.length ? computeBatchAspect(visible) : undefined),
    empty: visible.length ? 0 : 1 + (manual ? 0 : previous?.empty ?? 0) };
}

type Entry = { expired?: boolean; jump?: number; retryTarget?: number; data?: Feed; top?: number; touched: number; request?: AbortController; error?: unknown; moreError?: unknown };
const tabs = new Map<string, Map<string, Entry>>();
window.addEventListener('hp:browse-invalidated', event => {
  const source = (event as CustomEvent).detail?.source;
  for (const [site, entries] of tabs) if (!source || source === site) {
    entries.forEach(e => e.request?.abort());
    tabs.delete(site);
  }
});

export function useSourceFeed(query: Query, enabled: boolean, automatic: boolean, privateMode: boolean,
  version: number, dates: string, matches: (work: ApiWork) => boolean) {
  const sentinelRef = useRef<HTMLDivElement>(null);
  const [, redraw] = useReducer(n => n + 1, 0);
  const key = JSON.stringify([query, dates]);
  const entry = useMemo<Entry>(() => {
    const saved = enabled && !privateMode && tabs.get(query.source)?.get(key);
    return saved && Date.now() - saved.touched < 9 * 60_000 ? saved : { touched: Date.now() };
  }, [key, enabled, privateMode, version]);

  async function load(more: boolean, manual = false, target?: number) {
    let prior = more ? entry.data : undefined;
    let cursor = more ? prior?.cursor : target || entry.expired ? undefined : query.cursor;
    if (!enabled || entry.request || (more && !cursor)) return;
    const loaded = entry.data;
    if (target && loaded && !query.cursor && !entry.error) {
      const cards = document.querySelectorAll<HTMLElement>('#page-content [data-site-card]');
      const card = Array.from(cards).find(node => loaded.cardPages.get(node.dataset.siteCard!) === target);
      if (card) {
        if (target === 1) window.scrollTo(0, 0);
        else card.scrollIntoView({block: 'center', inline: 'nearest'});
        return;
      }
    }
    const resume = target && loaded?.cursor && !query.cursor && !entry.error && !entry.moreError &&
      target > loaded.lastPage ? loaded : undefined;
    if (resume) cursor = resume.cursor;
    const request = entry.request = new AbortController();
    entry.jump = target;
    entry.retryTarget = undefined;
    entry.error = entry.moreError = undefined;
    redraw();
    try {
      const traversed = new Set(resume?.visited);
      if (resume?.cursor) traversed.add(resume.cursor);
      for (let number = (resume?.lastPage ?? prior?.lastPage ?? 0) + 1; ; number++) {
        const page = await api.works({...query, cursor: cursor ?? undefined}, request.signal).catch(error => {
          if (!cursor || !expiredCursor(error) || request.signal.aborted) throw error;
          entry.expired = true;
          prior = undefined;
          more = false;
          number = 1;
          target = cursor = undefined;
          traversed.clear();
          return api.works({...query, cursor: undefined}, request.signal);
        });
        if (request.signal.aborted) return;
        const next = page.page.nextCursor;
        if (target && next && traversed.has(next)) throw new Error(t('分页链接重复，请重试重新加载。'));
        if (target && number < target && next) {
          traversed.add(next);
          cursor = next;
          continue;
        }
        const data = appendPage(prior, page, cursor ?? undefined, matches, manual, number);
        if (target) {
          data.visited = traversed;
          window.scrollTo(0, 0);
        }
        entry.data = data;
        break;
      }
      entry.touched = Date.now();
    } catch (error) {
      if (request.signal.aborted) return;
      if (error instanceof ApiError && ([401,403,404,423].includes(error.status) || ['AUTH','LOGIN_REQUIRED','NOT_FOUND'].includes(error.code ?? ''))) {
        tabs.delete(query.source);
        entry.data = undefined;
      }
      entry.retryTarget = target;
      if (more && entry.data) entry.moreError = error;
      else entry.error = error;
    } finally {
      if (entry.request === request) {
        entry.jump = undefined;
        entry.request = undefined;
        redraw();
      }
    }
  }

  useLayoutEffect(() => {
    if (!enabled) return;
    if (!privateMode) {
      const entries = tabs.get(query.source) ?? new Map<string, Entry>();
      entries.delete(key);
      entries.set(key, entry);
      if (entries.size > 8) entries.delete(entries.keys().next().value!);
      tabs.delete(query.source);
      tabs.set(query.source, entries);
      if (tabs.size > 16) tabs.delete(tabs.keys().next().value!);
    } else tabs.delete(query.source);
    if (!entry.data) void load(false);
    const frame = requestAnimationFrame(() => {
      if (entry.top !== undefined && !location.hash) window.scrollTo(0, entry.top);
    });
    return () => {
      cancelAnimationFrame(frame);
      entry.request?.abort();
      entry.jump = undefined;
      entry.request = undefined;
      entry.top = window.scrollY;
    };
  }, [entry]);

  const cursor = entry.data?.cursor;
  useEffect(() => {
    const node = sentinelRef.current;
    if (!node || !automatic || !cursor || entry.request || entry.error || entry.moreError || entry.data!.empty >= 4) return;
    let active = true;
    const observer = new IntersectionObserver(events => {
      if (active && document.hasFocus() && !document.hidden && events.at(-1)?.isIntersecting && entry.data?.cursor === cursor) void load(true);
    });
    const observe = () => {
      observer.disconnect();
      if (document.hasFocus() && !document.hidden) observer.observe(node);
    };
    observe();
    document.addEventListener('visibilitychange', observe);
    window.addEventListener('focus', observe);
    window.addEventListener('blur', observe);
    return () => {
      active = false;
      observer.disconnect();
      document.removeEventListener('visibilitychange', observe);
      window.removeEventListener('focus', observe);
      window.removeEventListener('blur', observe);
    };
  }, [entry, cursor, entry.request, automatic, entry.error, entry.moreError]);
  return { data: entry.data, loading: enabled && !entry.data && !entry.error, error: entry.error,
    jump: (page: number) => load(false, true, page),
    jumping: entry.jump !== undefined,
    cancelJump: () => { if (entry.jump !== undefined) entry.request?.abort(); },
    retry: () => load(false, true, entry.retryTarget), cursor, sentinelRef, moreError: entry.moreError,
    loadingMore: !!entry.request, loadMore: () => load(true, true) };
}
