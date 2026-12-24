import { createContext, useLayoutEffect, useRef, useSyncExternalStore, type MouseEvent, type ReactNode } from 'react';
import type { WorkTag } from '@hentai-park/domain-model';
import type { ApiWork, LibraryEntry, Source } from '../api.js';
import { onScrollIntent } from '../native.js';

export const AppNavigate = createContext<(to: string, replace?: boolean) => void>((to) => {
  window.location.assign(to);
});

export const SourceCatalog = createContext<{ data?: Source[]; loading: boolean; error?: unknown }>({ loading: true });
export const CollectionCatalog = createContext<{ data?: LibraryEntry[]; loading: boolean; error?: unknown }>({ loading: true });
export const SourceNames = createContext<Record<string, string>>({});
export type LibraryCategory = { id: string; name: string; version: number; sort: number };
export const CategoryCatalog = createContext<{
  names: Record<string, string>;
  items: LibraryCategory[];
  loading: boolean;
  error?: unknown;
  retry: () => void;
}>({ names: {}, items: [], loading: true, retry: () => {} });

export const settingsSectionTitles = {
  appearance: '外观',
  reading: '阅读',
  playback: '播放设置',
  shortVideo: '短视频',
  tavern: '模型连接设置',
  shelf: '收藏与下载',
  search: '搜索与翻译',
  network: '网络',
  privacy: '隐私与安全',
  subscriptions: '订阅与通知',
  filter: '内容过滤',
  storage: '存储',
  backup: '备份',
  about: '关于',
} as const;

export type Route = { path: string; label: string; href?: string };
export const routes: Route[] = [
  { path: '/discover', label: '发现' },
  { path: '/search', label: '搜索' },
  { path: '/library', label: '收藏' },
  { path: '/downloads', label: '下载' },
  { path: '/subscriptions', label: '订阅' },
  { path: '/history', label: '历史' },
  { path: '/tavern', label: '酒馆' },
  { path: '/sites', label: '内容站点' },
  { path: '/settings', label: '设置' },
  { path: '/sources', label: '站点管理' },
];

export function searchSelectionQuery() {
  const params = new URLSearchParams(window.location.search);
  const selected = new URLSearchParams();
  for (const name of ['sources', 'mediaKind', 'category']) {
    for (const value of params.getAll(name)) selected.append(name, value);
  }
  return selected.size ? '&' + selected.toString() : '';
}

export function currentRoute() {
  return window.location.pathname + window.location.search + window.location.hash;
}

export function tagHref(tag: WorkTag) {
  return (
    '/search?q=' +
    encodeURIComponent(tag.keyword ?? '') +
    '&scope=all&source=' +
    encodeURIComponent(tag.source) +
    (tag.filters ? '&filters=' + encodeURIComponent(JSON.stringify(tag.filters)) : '')
  );
}

export function canSearchTag(tag: WorkTag) {
  return Boolean(tag.keyword || (tag.filters && Object.keys(tag.filters).length));
}

export function hrefFor(work: Pick<ApiWork, 'source' | 'workId' | 'category' | 'presentation'>) {
  if (work.presentation === 'post') {
    return '/post/' + [work.source, work.workId].map(encodeURIComponent).join('/');
  }
  if (work.category === 'shortvideo') {
    const path = '/source/' + encodeURIComponent(work.source);
    const params = new URLSearchParams();
    if (window.location.pathname === path) {
      const current = new URLSearchParams(window.location.search);
      for (const key of ['feed', 'link', 'filters', 'cursor']) {
        const value = current.get(key);
        if (value !== null) params.set(key, value);
      }
    }
    params.set('work', work.workId);
    return path + '?' + params.toString();
  }
  return '/work/' + encodeURIComponent(work.source) + '/' + encodeURIComponent(work.workId);
}

export function navigateClick(event: MouseEvent, navigate: (to: string) => void, href: string) {
  if (event.button === 0 && !event.metaKey && !event.ctrlKey && !event.shiftKey && !event.altKey) {
    event.preventDefault();
    navigate(href);
  }
}

export function identityMatches(key: string, source: string, workId: string) {
  try {
    const parts = JSON.parse(key.replace(/^download:/, ''));
    return parts[0] === source && parts[1] === workId;
  } catch {
    return false;
  }
}

export const ActiveRoot = createContext(true);
/** Keeps root tab trees mounted across switches while preserving each root view's window scrollY synchronously. */
export function KeepAliveView({
  active,
  storageKey,
  resetOnKeyChange = false,
  incognito,
  children,
}: {
  active: boolean;
  storageKey?: string;
  resetOnKeyChange?: boolean;
  incognito?: boolean;
  children: ReactNode;
}) {
  const scrollByKey = useRef(new Map<string | undefined, number>());
  const previousKey = useRef(storageKey);
  const restoring = useRef(false);

  // Capture scrollY synchronously on user scroll while active — BEFORE display:none collapses the DOM to 0.
  useLayoutEffect(() => {
    if (!active || typeof window === 'undefined') return;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const flush = () => {
      if (timer !== undefined) {
        clearTimeout(timer);
        timer = undefined;
      }
      if (storageKey && incognito === false) {
        try {
          sessionStorage.setItem(`hp-scroll:${storageKey}`, String(scrollByKey.current.get(storageKey) ?? 0));
        } catch {
          /* optional */
        }
      }
    };
    const onScroll = () => {
      if (restoring.current) return;
      scrollByKey.current.set(storageKey, window.scrollY);
      if (timer === undefined && storageKey && incognito === false) {
        timer = setTimeout(flush, 200);
      }
    };
    window.addEventListener('scroll', onScroll, { passive: true });
    window.addEventListener('pagehide', flush);
    return () => {
      flush();
      window.removeEventListener('pagehide', flush);
      window.removeEventListener('scroll', onScroll);
    };
  }, [active, storageKey, incognito]);

  useLayoutEffect(() => {
    if (!active) return;
    let target = scrollByKey.current.get(storageKey) ?? 0;
    if (resetOnKeyChange && previousKey.current !== storageKey) {
      target = 0;
    } else if (storageKey && !scrollByKey.current.has(storageKey) && incognito === false) {
      try {
        const stored = Number(sessionStorage.getItem(`hp-scroll:${storageKey}`));
        if (Number.isFinite(stored) && stored > 0) target = stored;
      } catch { /* This tab still has its in-memory positions. */ }
    }
    previousKey.current = storageKey;
    if (incognito !== undefined || target > 0) scrollByKey.current.set(storageKey, target);
    // Returning to a shelf can precede the async cards that give it its height.
    // Keep the original target until it is reachable or the user takes over.
    restoring.current = true;
    const restore = () => {
      if (!restoring.current) return;
      window.scrollTo({ top: target, behavior: 'auto' });
      if (Math.abs(window.scrollY - target) < 1) finish();
    };
    const observer = new ResizeObserver(restore);
    const finish = () => {
      restoring.current = false;
      observer.disconnect();
      stopListening();
      clearTimeout(timeout);
    };
    const stopListening = onScrollIntent(finish);
    const timeout = setTimeout(finish, 3000);
    observer.observe(document.body);
    restore();
    return finish;
  }, [active, storageKey, resetOnKeyChange, incognito]);

  return (
    <div className="root-page" hidden={!active} aria-hidden={!active || undefined} style={active ? undefined : { display: 'none' }}>
      <ActiveRoot.Provider value={active}>{children}</ActiveRoot.Provider>
    </div>
  );
}

const settingsQuery = '(max-width: 900px)';
const compactSettings = () => window.matchMedia(settingsQuery).matches;
function subscribeSettingsLayout(update: () => void) {
  const media = window.matchMedia(settingsQuery);
  media.addEventListener('change', update);
  return () => media.removeEventListener('change', update);
}

/** The desktop split pane keeps one scroll position. Narrow screens navigate into each group. */
export function SettingsRoot({active, section, incognito, children}: {
  active: boolean;
  section: string | null;
  incognito?: boolean;
  children: ReactNode;
}) {
  const compact = useSyncExternalStore(subscribeSettingsLayout, compactSettings, () => false);
  const detail = compact && section && Object.hasOwn(settingsSectionTitles, section) ? section : undefined;
  return (
    <KeepAliveView active={active} incognito={incognito}
      storageKey={detail ? '/settings?section=' + detail : '/settings'} resetOnKeyChange={!!detail}>
      {children}
    </KeepAliveView>
  );
}
