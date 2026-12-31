import { useCallback, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { EmptyState, SegmentedTabs, StatusMessage, confirmAction } from '@hentai-park/design-system';
import { workIdentityKey } from '@hentai-park/domain-model';
import { ApiError, type Source, allPages, api, historyScopeKey, request, type ApiWork, type LibraryEntry, type LibraryUpdateItem } from '../api.js';
import { ActiveRoot, CategoryCatalog, CollectionCatalog, SourceCatalog, SourceNames, navigateClick } from '../app/app-context.js';
import { categoryLabels, domainOrder, NavigationIcon } from '../browse-ui.js';
import { CategoryEditor } from '../collection-controls.js';
import { CoverImage } from '../cover-image.js';
import {AuthorShelf} from '../author-playlists.js';
import { LibraryManagement } from '../data-controls.js';
import { t, useLanguage } from '../i18n.js';
import { readingPageLabel } from '../reading-progress.js';
import { LibraryBatch } from '../library-batch.js';
import { LibraryMigration } from '../library-migration.js';
import { SourceAccountSheet, useSiteAccount } from '../shared/source-account-sheet.js';
import { useBackDismissable, useSharedState } from '../native.js';
import { PageHeader, StateView, errorMessage, useAsync, useServerVersion } from '../page-ui.js';
import { PreferenceFields } from '../preference-fields.js';
import { usePreferences } from '../preferences.js';
import { useHistoryRead } from '../progress-index.js';
import { historyConflictMessage } from '../shared/history-removal.js';
import { HistoryRemovalDetails } from '../shared/history-removal-details.js';
import { SelectionExit, ShelfTools, useSelectionCancel } from '../shared/shelf-tools.js';
import { RecentChangesPanel } from '../shared/recent-changes.js';
import { TabChangesContext } from '../shared/tab-changes.js';
import { WorkGrid } from '../shared/work-card.js';

type UpdateSnapshot = {
  version: number;
  items: LibraryUpdateItem[];
  pages: number;
  cursor?: string | null;
  seen: Set<string>;
};

function useLibraryUpdates(enabled: boolean, version: number) {
  const [request, setRequest] = useState({ pages: 1, attempt: 0 });
  const previous = useRef<UpdateSnapshot | undefined>(undefined);
  const state = useAsync(async signal => {
    if (!enabled) return;
    // Append only to the current version. Refresh all visible pages as one snapshot.
    const old = previous.current;
    const append = old && old.version === version && request.pages === old.pages + 1 && old.cursor;
    const snapshot: UpdateSnapshot = append
      ? { ...old, items: [...old.items], seen: new Set(old.seen) }
      : { version, items: [], pages: 0, seen: new Set() };
    const ids = new Set(snapshot.items.map(updateId));
    do {
      const page = await api.libraryUpdates({ limit: 100, cursor: snapshot.cursor ?? undefined }, signal);
      signal.throwIfAborted();
      for (const item of page.items) {
        const id = updateId(item);
        if (!ids.has(id)) {
          ids.add(id);
          snapshot.items.push(item);
        }
      }
      snapshot.pages++;
      snapshot.cursor = page.page?.nextCursor;
      if (!snapshot.cursor) break;
      if (snapshot.seen.has(snapshot.cursor)) throw new Error(t('服务端返回了重复分页游标'));
      snapshot.seen.add(snapshot.cursor);
    } while (snapshot.pages < request.pages);
    return snapshot;
  }, [enabled], undefined, { refreshKey: enabled ? [version, request.pages, request.attempt].join('/') : '' });
  useLayoutEffect(() => { previous.current = state.data; }, [state.data]);
  useEffect(() => { if (!enabled) setRequest({ pages: 1, attempt: 0 }); }, [enabled]);
  return {
    ...state,
    retry: () => setRequest(current => ({ ...current, attempt: current.attempt + 1 })),
    more: () => setRequest(current => ({ ...current, pages: (state.data?.pages ?? 0) + 1 })),
  };
}

function updateId(item: LibraryUpdateItem) {
  return JSON.stringify([item.source, item.workId, item.chapterId]);
}

export function LibraryPage({
  navigate,
  view,
  category,
}: {
  navigate: (to: string, replace?: boolean) => void;
  view: 'favorites' | 'history' | 'continue' | 'recent';
  category: string;
}) {
  const prefs = usePreferences();
  const p = prefs.settings;
  const shared = useSharedState();
  const categoryNames = useContext(CategoryCatalog).names;
  const sourceNames = useContext(SourceNames);
  const { favorites } = useContext(TabChangesContext);
  const historyMode = view === 'history' || view === 'continue';
  const historyCategories = historyMode ? new URLSearchParams(window.location.search).get('categories') ?? undefined : undefined;
  const collection = useContext(CollectionCatalog);
  // The shell forwards a local invalidation as a server update after 140 ms.
  // Merge both before reloading all visible pages or replacing a retry button.
  const readingVersion = useServerVersion(
    ['chapter.progressed', 'work.updated', 'collection.changed', 'account.updated', 'plugin.installed', 'backup.restored'],
    true, view === 'recent' ? 200 : undefined,
  );
  const sourceState = useContext(SourceCatalog);
  const active = useContext(ActiveRoot);
  const params = new URLSearchParams(window.location.search);
  const siteOrigin = active && view === 'favorites' && window.location.hash !== '#library-management'
    ? params.get('favoriteSite') ?? '' : '';
  const origins = (sourceState.data ?? []).filter(site => site.enabled && site.installed !== false &&
    (site.manifest?.capabilities as Record<string,unknown> | undefined)?.favorites === true);
  const remote = view === 'favorites' && origins.find(site => site.source === siteOrigin);
  const accountVersion = useServerVersion(['account.updated','plugin.installed','backup.restored']);
  const [checking, setChecking] = useState(false);
  const [checkMessage, setCheckMessage] = useState('');
  const activeCheck = useRef<AbortController | null>(null);
  useEffect(() => {
    setChecking(false);
    setCheckMessage('');
    return () => {
      activeCheck.current?.abort();
      activeCheck.current = null;
    };
  }, [category, view]);

  const takeHistory = useHistoryRead(active && historyCategories === undefined);
  const reading = useAsync(
    async signal => {
      const [history, works] = await Promise.all([
        takeHistory() ?? allPages(params => api.history({ ...params, categories: historyCategories }, signal), signal),
        request<{ items: ApiWork[] }>('/api/v1/library/works', { signal }),
      ]);
      return { history, works: works.items };
    },
    [historyCategories], undefined, { refreshKey: readingVersion },
  );
  const language = useLanguage();
  const updatesFeed = useLibraryUpdates(view === 'recent', readingVersion);
  const updatesList = useRef<HTMLUListElement>(null);
  const focusAfterLoad = useRef<number | null>(null);
  useLayoutEffect(() => {
    if (updatesFeed.loading || updatesFeed.refreshing) return;
    const start = focusAfterLoad.current;
    focusAfterLoad.current = null;
    if (start === null || updatesFeed.error || !updatesList.current) return;
    const row = updatesList.current.children.item(start) ?? updatesList.current.lastElementChild;
    row?.querySelector('a')?.focus();
  }, [updatesFeed.data, updatesFeed.loading, updatesFeed.refreshing, updatesFeed.error]);

  const checkUpdates = async () => {
    if (activeCheck.current) {
      activeCheck.current.abort();
      return;
    }
    const current = new AbortController();
    activeCheck.current = current;
    setChecking(true);
    setCheckMessage(t('正在检查收藏更新'));
    try {
      const result = await request<{
        checked: number; updated: number; errors?: number; items?: { status: string }[];
      }>('/api/v1/library/check-updates', {
        method: 'POST',
        body: JSON.stringify(category ? { category } : {}),
        signal: current.signal,
      });
      if (activeCheck.current !== current) return;
      const count = (status: string) => result.items?.filter(item => item.status === status).length ?? 0;
      const failed = result.errors ?? count('error');
      const skipped = count('skipped');
      const incomplete = count('incomplete');
      setCheckMessage([
        t('共 {value0} 项', { value0: result.checked }),
        t('更新') + ' ' + result.updated,
        failed && t('失败') + ' ' + failed,
        incomplete && t('未完成') + ' ' + incomplete,
        skipped && t('已跳过') + ' ' + skipped,
      ].filter(Boolean).join(' · '));
    } catch (reason) {
      if (activeCheck.current === current) setCheckMessage(current.signal.aborted ? t('已取消') : errorMessage(reason));
    } finally {
      if (activeCheck.current === current) {
        activeCheck.current = null;
        setChecking(false);
        window.dispatchEvent(new Event('hp:invalidate'));
      }
    }
  };

  const data = collection.data && reading.data ? { library: collection.data, ...reading.data } : undefined;

  const emptyShelf = view === 'favorites' && data?.library.some(item => item.favorite) === false;
  const emptyHistory = historyMode && data?.history.length === 0 && !historyCategories;
  const manage = active && !historyMode && window.location.hash === '#library-management';
  const management = useRef<HTMLDetailsElement>(null);
  useEffect(() => {
    if (!manage) return;
    const details = management.current;
    if (!details) return;
    details.open = true;
    const frame = requestAnimationFrame(() => {
      details.querySelector('summary')?.focus({ preventScroll: true });
      details.scrollIntoView({ block: 'start' });
    });
    return () => cancelAnimationFrame(frame);
  }, [manage, remote, emptyShelf]);
  const display = params.get('display') ?? String(p[view === 'history' || view === 'continue' ? 'historyDisplay' : 'libraryDisplay']);
  const sort = params.get('sort') ?? (historyMode ? 'read' : String(p.librarySort));
  const ascending = p.librarySortAsc === true;
  const filter = params.get('q') ?? '';
  const historySource = params.get('source') ?? '';
  const requestedPage = Number(params.get('page'));
  const pageSize = 24;

  const url = (patch: Record<string, string>) => {
    const next = new URLSearchParams(window.location.search);
    for (const [key, value] of Object.entries(patch)) {
      if (value) next.set(key, value);
      else next.delete(key);
    }
    return (view === 'history' || view === 'continue' ? '/history' : '/library') + (next.size ? '?' + next.toString() : '');
  };

  const byKey = useMemo(
    () => new Map((data?.works ?? []).map((work) => [workIdentityKey({ source: work.source, id: work.workId }), work])),
    [data?.works],
  );
  const historyByWorkKey = useMemo(() => {
    const map = new Map<string, NonNullable<typeof data>['history']>();
    for (const row of data?.history ?? []) {
      const key = workIdentityKey({ source: row.source, id: row.workId });
      const list = map.get(key);
      if (list) list.push(row);
      else map.set(key, [row]);
    }
    return map;
  }, [data?.history]);
  const completedDownloadWorkKeys = useMemo(() => {
    const set = new Set<string>();
    if (!p.libraryFilterDownloaded) return set;
    for (const row of Object.values(shared.downloads)) {
      if (row.status !== 'completed') continue;
      try {
        const parts = JSON.parse(row.key.replace(/^download:/, ''));
        if (typeof parts[0] === 'string' && typeof parts[1] === 'string') {
          set.add(workIdentityKey({ source: parts[0], id: parts[1] }));
        }
      } catch {
        /* Ignore malformed download keys */
      }
    }
    return set;
  }, [shared.downloads, p.libraryFilterDownloaded]);

  const lowerFilter = filter.toLocaleLowerCase();
  const matches = useCallback(
    (item: { source: string; workId: string; workTitle?: string | null }) =>
      !lowerFilter ||
      [item.source, item.workId, item.workTitle ?? byKey.get(workIdentityKey({ source: item.source, id: item.workId }))?.title ?? '']
        .join(' ')
        .toLocaleLowerCase()
        .includes(lowerFilter),
    [lowerFilter, byKey],
  );
  const sourceFilter = Array.isArray(p.libraryFilterSources) ? (p.libraryFilterSources as string[]) : [];
  const sourceFilterSet = useMemo(() => (sourceFilter.length ? new Set(sourceFilter) : undefined), [p.libraryFilterSources]);

  const allRows = useMemo(() => {
    if (historyMode) return [];
    const extraMatch = (item: { source: string; workId: string }) => {
      const key = workIdentityKey({ source: item.source, id: item.workId });
      const work = byKey.get(key);
      const hist = historyByWorkKey.get(key) ?? [];
      return (
        (!sourceFilterSet || sourceFilterSet.has(item.source)) &&
        (p.libraryFilterKind === 'all' || work?.mediaKind === p.libraryFilterKind) &&
        (!p.libraryFilterDownloaded || completedDownloadWorkKeys.has(key)) &&
        (!p.libraryFilterUnread ||
          (work?.unreadCount != null ? work.unreadCount > 0 : !hist.length || hist.some((row) => row.readState !== 'read')))
      );
    };
    const sortValue = (item: LibraryEntry) => {
      const key = workIdentityKey({ source: item.source, id: item.workId });
      const work = byKey.get(key);
      return sort === 'title'
        ? work?.title ?? item.workId
        : sort === 'read'
          ? historyByWorkKey.get(key)?.[0]?.updatedAt ?? ''
          : sort === 'updated'
            ? work?.contentUpdatedAt ?? item.updatedAt
            : item.favoritedAt ?? item.updatedAt;
    };
    return (data?.library ?? [])
      .filter((item) => item.favorite && (!category || item.categoryIds.includes(category)))
      .filter(matches)
      .filter(extraMatch)
      .filter((item) => view !== 'recent' || Boolean(byKey.get(workIdentityKey({ source: item.source, id: item.workId }))?.contentUpdatedAt))
      .sort((a, b) => (ascending ? 1 : -1) * sortValue(a).localeCompare(sortValue(b)));
  }, [
    historyMode,
    data?.library,
    category,
    matches,
    byKey,
    historyByWorkKey,
    sourceFilterSet,
    p.libraryFilterKind,
    p.libraryFilterDownloaded,
    completedDownloadWorkKeys,
    p.libraryFilterUnread,
    view,
    sort,
    ascending,
  ]);

  const history = useMemo(() => {
    if (!historyMode) return [];
    return (data?.history ?? [])
      .filter((item) => !historySource || item.source === historySource)
      .filter(matches)
      .filter((item) => view !== 'continue' || (item.readState !== 'read' && (item.pageCount == null || item.page == null || item.page + 1 < item.pageCount)))
      .sort((a, b) =>
        sort === 'title'
          ? (a.workTitle ?? byKey.get(workIdentityKey({ source: a.source, id: a.workId }))?.title ?? a.workId).localeCompare(
              b.workTitle ?? byKey.get(workIdentityKey({ source: b.source, id: b.workId }))?.title ?? b.workId,
              'zh-CN',
            )
          : (b.updatedAt ?? '').localeCompare(a.updatedAt ?? ''),
      );
  }, [historyMode, data?.history, historySource, matches, byKey, view, sort]);

  const updates = updatesFeed.data?.items.filter(matches) ?? [];
  const total = historyMode ? history.length : view === 'recent' ? updates.length : allRows.length;

  // A deletion or a filter may remove the last page. Clamp before deriving the
  // selected rows, then correct the active URL once the data has settled.
  const last = Math.max(1, Math.ceil(total / pageSize));
  const page = Number.isSafeInteger(requestedPage) && requestedPage > 0 ? Math.min(last, requestedPage) : 1;
  const correctedPage = active && view !== 'recent' && requestedPage > page && data && prefs.ready &&
    !collection.loading && !collection.error && !reading.refreshing && !reading.error
    ? url({ page: page > 1 ? String(page) : '' }) + window.location.hash : undefined;
  useEffect(() => {
    if (correctedPage) navigate(correctedPage, true);
  }, [correctedPage, navigate]);

  const rows = useMemo(() => allRows.slice((page - 1) * pageSize, page * pageSize), [allRows, page, pageSize]);
  const works = useMemo(
    () =>
      rows
        .map((item) => byKey.get(workIdentityKey({ source: item.source, id: item.workId })))
        .filter((item): item is ApiWork => Boolean(item)),
    [rows, byKey],
  );
  const unavailable = useMemo(
    () => rows.filter((item) => !byKey.has(workIdentityKey({ source: item.source, id: item.workId }))),
    [rows, byKey],
  );
  const categories = useMemo(
    () => [...new Set((data?.library ?? []).flatMap((item) => item.categoryIds))].sort(),
    [data?.library],
  );

  const [checked, setSelected] = useState<string[]>([]);
  const [selecting, setSelecting] = useState(false);
  const [showBlocked, setShowBlocked] = useState(false);
  const visibleHistory = useMemo(() => history.slice((page - 1) * pageSize, page * pageSize), [history, page]);
  const selectable = useMemo(() => {
    if (historyMode) return new Set(visibleHistory.map(historyScopeKey));
    return new Set(works.filter(work => showBlocked || !work.blocked)
      .map(work => workIdentityKey({ source: work.source, id: work.workId })));
  }, [historyMode, visibleHistory, works, showBlocked]);
  // A preference change can hide rows before an effect has pruned old checkmarks.
  const selected = checked.filter(key => selectable.has(key));
  const selectedRows = rows.filter(item => selected.includes(workIdentityKey({ source: item.source, id: item.workId })));
  const selectedHistory = visibleHistory.filter(row => selected.includes(historyScopeKey(row)));
  const selectionVersion = JSON.stringify(historyMode
    ? selectedHistory.map(row => [historyScopeKey(row), row.updatedAt])
    : selectedRows.map(row => [row.source, row.workId, row.version]));
  const liveSelection = useRef('');
  useLayoutEffect(() => {
    liveSelection.current = selectionVersion;
    return () => { liveSelection.current = ''; };
  }, [selectionVersion]);
  useEffect(() => {
    setSelected(keys => keys.every(key => selectable.has(key)) ? keys : keys.filter(key => selectable.has(key)));
  }, [selectable]);
  const [selectionBusy, setSelectionBusy] = useState(false);
  const [selectionError, setSelectionError] = useState('');
  const exitSelection = useCallback(() => {
    setSelected([]);
    setSelecting(false);
  }, []);
  useEffect(() => {
    if (remote && !selectionBusy && (selecting || selected.length)) exitSelection();
  }, [remote, selectionBusy, selecting, selected.length, exitSelection]);
  const { origin, cancelSelection } = useSelectionCancel(active && (selecting || selected.length > 0) && !selectionBusy, exitSelection);
  const toggleSelected = (key: string) => {
    if (selectionBusy || !selectable.has(key)) return;
    if (document.activeElement instanceof HTMLInputElement) origin.current = document.activeElement;
    setSelected(value => value.includes(key) ? value.filter(item => item !== key) : [...value, key]);
  };

  const refreshSelection = useRef<HTMLButtonElement>(null);
  useLayoutEffect(() => {
    if (active && selectionError && !selectionBusy && document.activeElement === document.body) {
      refreshSelection.current?.focus();
    }
  }, [active, selectionError, selectionBusy]);
  const removalFailed = (error: unknown) => {
    const conflict = historyMode ? historyConflictMessage(error) : undefined;
    if (conflict) exitSelection();
    setSelectionError(conflict ?? errorMessage(error));
  };

  const removeSelected = async () => {
    if (!selected.length || selectionBusy) return;
    const ok = await confirmAction({
      title: t(historyMode ? '删除选中的历史记录？' : '取消收藏选中的作品？'),
      description: historyMode
        ? <HistoryRemovalDetails entries={selectedHistory.map(entry => ({
            ...entry,
            workTitle: entry.workTitle ?? byKey.get(workIdentityKey({ source: entry.source, id: entry.workId }))?.title,
          }))} />
        : t('已选 {value0}', { value0: selected.length }),
      confirmLabel: historyMode ? t('删除历史') : t('移除收藏'),
      danger: true,
    });
    if (!ok) return;
    if (liveSelection.current !== selectionVersion) {
      if (historyMode) exitSelection();
      setSelectionError(t(historyMode ? '历史记录已变化，本次未删除。请核对后重试。' : '内容已发生变化，请刷新后重试。'));
      return;
    }
    setSelectionBusy(true);
    setSelectionError('');
    try {
      if (historyMode) {
        await api.deleteHistoryEntries(selectedHistory);
        setSelected([]);
      } else {
        const results = await Promise.allSettled(
          selected.map((key) => {
            const item = selectedRows.find((row) => workIdentityKey({ source: row.source, id: row.workId }) === key);
            return item
              ? api.setLibrary({
                  source: item.source,
                  workId: item.workId,
                  favorite: false,
                  categoryIds: item.categoryIds,
                  version: item.version,
                })
              : Promise.reject(new Error(t('内容已发生变化，请刷新后重试。')));
          }),
        );
        const failed = selected.filter((_, index) => results[index]?.status === 'rejected');
        setSelected(failed);
        if (failed.length) setSelectionError(t('部分操作失败，失败项仍处于选中状态。'));
      }
    } catch (error) {
      removalFailed(error);
    } finally {
      setSelectionBusy(false);
    }
  };

  useEffect(() => {
    setSelected([]);
  }, [view, page, active]);
  useEffect(() => {
    setSelectionError('');
    setShowBlocked(false);
  }, [view, historySource, historyCategories, category, filter, page]);

  const clearRows = data?.history.filter(row => !historySource || row.source === historySource) ?? [];
  const clearCount = view === 'history' && !filter.trim() && history.length === clearRows.length ? clearRows.length : 0;
  const clearHistoryScope = async () => {
    if (!clearCount || selectionBusy) return;
    const scope = [historySource && (sourceNames[historySource] ?? historySource),
      historyCategories?.split(',').map(key => t(categoryLabels[key] ?? key)).join(' / ')]
      .filter(Boolean).join(' · ');
    if (!await confirmAction({
      title: scope ? t('清空此范围的访问历史？') : t('清空全部访问历史？此操作不删除收藏或下载。'),
      description: [scope, t('将清空 {count} 条访问历史，不受文字搜索或未读筛选限制。', { count: clearCount })].filter(Boolean).join(' · '),
      confirmLabel: t('清空历史'),
      danger: true,
    })) return;
    setSelectionBusy(true);
    setSelectionError('');
    try {
      await api.clearHistoryScope(clearRows, historySource || undefined, historyCategories);
      setSelected([]);
    } catch (error) {
      removalFailed(error);
    } finally {
      setSelectionBusy(false);
    }
  };

  const distinctLibrarySources = [...new Set([
    ...(data?.library ?? []).filter(row => row.favorite).map(row => row.source),
    ...sourceFilter,
  ])];

  return (
    <>
      <PageHeader title={t(historyMode ? '历史' : remote ? '原站收藏' : '书架')}>
        {!remote && (!emptyShelf || !!updatesFeed.data?.items.length) && !historyMode ? (
          <SegmentedTabs
            ariaLabel={t('书架视图')}
            value={view === 'recent' ? 'recent' : 'favorites'}
            onChange={(next) => navigate(next === 'recent' ? '/library?view=recent' : '/library')}
            items={[
              { value: 'favorites', label: t('收藏') },
              { value: 'recent', label: t('更新'), badge: updatesFeed.data?.cursor ? undefined : updatesFeed.data?.items.length || undefined },
            ]}
          />
        ) : null}
        {remote && <a className="chip" href={url({favoriteSite: ''})}
          onClick={event => navigateClick(event, navigate, url({favoriteSite: ''}))}>{t('本地收藏')}</a>}
        {view === 'favorites' && !selecting && !selected.length && origins.length > 0 &&
          <select aria-label={t('原站收藏')}
            value={remote ? remote.source : ''}
            onChange={event => navigate(url({favoriteSite: event.target.value}))}>
            {!remote && <option value="" disabled>{t('原站收藏')}</option>}
            {origins.map(site => <option key={site.source} value={site.source}>
              {String(site.manifest?.name ?? site.source)}
            </option>)}
          </select>}
        <a
          className="shelf-history-link"
          href={historyMode ? '/library' : '/history'}
          onClick={(event) => navigateClick(event, navigate, event.currentTarget.getAttribute('href')!)}
        >
          {t(historyMode ? '书架' : '历史')} <span aria-hidden="true">›</span>
        </a>
        {historyMode && clearCount > 0 ? (
          <button className="chip danger-action" disabled={selectionBusy || !clearCount || !!selected.length}
            onClick={() => void clearHistoryScope()}>
            {t('清空历史')}
          </button>
        ) : null}
      </PageHeader>
      {selectionError ? (
        <StatusMessage tone="danger" title={selectionError}>
          <button ref={refreshSelection} className="chip" disabled={selectionBusy} onClick={() => {
            setSelectionError('');
            window.dispatchEvent(new Event('hp:retry-read'));
          }}>{t('刷新')}</button>
        </StatusMessage>
      ) : null}
      <span className="sr-only" role="status">{prefs.busy ? t('正在保存…') : ''}</span>
      {prefs.error ? <p role="status">{prefs.error}</p> : null}
      {remote ? <SiteFavorites key={siteOrigin} site={remote} accountVersion={accountVersion}
        list={display === 'list'} navigate={navigate} /> : <>

      {selecting || selected.length ? (
        <div className="selection-toolbar action-row" role="group" aria-label={t('批量选择')} aria-busy={selectionBusy}>
          <strong aria-live="polite">{t('已选 {value0}', { value0: selected.length })}</strong>
          {!historyMode && selected.length > 0 ? (
            <>
              <LibraryBatch
                items={selectedRows}
                incognito={p.incognito === true || !prefs.ready}
                busy={selectionBusy} setBusy={setSelectionBusy}
                onComplete={(failed) => setSelected(failed.map((item) => workIdentityKey({ source: item.source, id: item.workId })))}
              />
              <LibraryMigration
                disabled={selectionBusy} items={selectedRows}
                works={data?.works ?? []}
                sources={sourceState.data ?? []}
                incognito={p.incognito === true}
                onComplete={(failed) => setSelected(failed.map((item) => workIdentityKey({ source: item.source, id: item.workId })))}
              />
            </>
          ) : null}
          {selected.length > 0 ? (
            <button className="chip danger-action" disabled={selectionBusy} onClick={() => void removeSelected()}>
              {historyMode ? t('删除历史') : t('移除收藏')}
            </button>
          ) : null}
          <SelectionExit busy={selectionBusy} cancel={cancelSelection} />
        </div>
      ) : null}

      {active && view === 'favorites' && !selecting && !selected.length && <RecentChangesPanel
        changes={favorites} title={t('近期收藏更改')} className="recent-favorites"
        label={row => t(row.favorite ? '已在本地收藏' : '已取消本地收藏')}
        undoRow={async row => {
          await favorites.undo(row);
          return t(row.favorite ? '已取消本地收藏' : '已在本地收藏') + ' · ' + row.title;
        }} />}

      {emptyShelf && (
        <div className="first-favorite">
          <EmptyState icon={<NavigationIcon name="favorite" />} title={t('暂无收藏')} detail={t('可在作品详情中收藏或编辑分类。')}
            action={<a className="primary-link" href="/discover" onClick={(event) => navigateClick(event, navigate, '/discover')}>
              {t('发现')}
            </a>} />
        </div>
      )}

      {historyMode && !emptyHistory && (
        <label className="history-mode-switch">
          <input
            type="checkbox"
            checked={view === 'continue'}
            onChange={(event) => navigate(url({ mode: event.target.checked ? 'continue' : '', page: '' }))}
          />
          {t('继续阅读')}
        </label>
      )}
      {checkMessage ? <p role="status">{checkMessage}</p> : null}

      {!emptyHistory && <ShelfTools reveal={manage} compact={emptyShelf} title={t(historyMode ? '搜索' : '查找收藏')} value={filter}
        onChange={value => navigate(url({ q: value, page: '' }), true)} total={total}
        lookup={!emptyShelf && view !== 'recent'}
        filtered={historyMode ? Boolean(historySource || historyCategories) :
          !!(sourceFilter.length || p.libraryFilterKind !== 'all' || p.libraryFilterDownloaded || p.libraryFilterUnread)}>
        {!emptyShelf && !emptyHistory && view !== 'recent' && (
          <div className="history-toolbar">
            <div className="history-primary-filters">
              {historyMode && <label>
                {t('内容范围')}
                <select value={historyCategories ?? 'all'} onChange={(event) => navigate(url({
                  categories: event.target.value === 'all' ? '' : event.target.value, source: '', page: '',
                }))}>
                  <option value="all">{t('全部')}</option>
                  {historyCategories !== undefined && !domainOrder.some(key => key === historyCategories) &&
                    <option value={historyCategories}>{historyCategories.split(',').map(key => t(categoryLabels[key] ?? key)).join(' / ') || t('没有结果')}</option>}
                  {domainOrder.map(key => <option key={key} value={key}>{t(categoryLabels[key] ?? key)}</option>)}
                </select>
              </label>}
              {historyMode && <label>
                {t('筛选站点')}
                <select value={historySource} onChange={(event) => navigate(url({ source: event.target.value, page: '' }))}>
                  <option value="">{t('全部站点')}</option>
                  {[...new Set([historySource, ...(data?.history ?? []).map((entry) => entry.source)].filter(Boolean))].sort().map((source) =>
                    <option key={source} value={source}>{sourceNames[source] ?? source}</option>)}
                </select>
              </label>}
              <label>
                {t('排序')}
                <select
                  aria-label={t(historyMode ? '排序' : '收藏排序')}
                  value={sort}
                  onChange={(event) => {
                    const value = event.target.value;
                    if (historyMode) navigate(url({ sort: value, page: '' }));
                    else void prefs.save({ librarySort: value }).then(() => navigate(url({ sort: value, page: '' })));
                  }}
                >
                  {!historyMode && <option value="added">{t('收藏时间')}</option>}
                  <option value="read">{t('阅读时间')}</option>
                  {!historyMode && <option value="updated">{t('最近更新')}</option>}
                  <option value="title">{t('标题')}</option>
                </select>
              </label>
              <label>
                {t('视图')}
                <select
                  aria-label={t(historyMode ? '历史视图' : '收藏视图')}
                  value={display}
                  onChange={(event) => {
                    const value = event.target.value;
                    void prefs
                      .save({ [historyMode ? 'historyDisplay' : 'libraryDisplay']: value })
                      .then(() => navigate(url({ display: value })));
                  }}
                >
                  <option value="grid">{t('网格')}</option>
                  <option value="list">{t('列表')}</option>
                </select>
              </label>
            </div>
            {!historyMode && <details className="history-advanced">
              <summary>{t('筛选与显示')}</summary>
              <div className="history-advanced-fields">
                <PreferenceFields
                  keys={['librarySortAsc', 'libraryFilterKind', 'libraryFilterDownloaded', 'libraryFilterUnread']}
                  disabled={!prefs.ready}
                  settings={p}
                  onChange={(patch) => void prefs.save(patch)}
                />
                {distinctLibrarySources.length > 0 ? (
                  <div style={{ gridColumn: '1 / -1' }}>
                    <small className="muted">{t('站点筛选')}</small>
                    <div className="multi-pill-group">
                      {distinctLibrarySources.map((src) => {
                        const active = sourceFilter.includes(src);
                        return (
                          <button
                            key={src}
                            type="button"
                            className={`chip ${active ? 'active' : ''}`}
                            aria-pressed={active}
                            onClick={() =>
                              void prefs.save({
                                libraryFilterSources: active ? sourceFilter.filter((s) => s !== src) : [...sourceFilter, src],
                              })
                            }
                          >
                            {sourceNames[src] ?? src}
                          </button>
                        );
                      })}
                    </div>
                  </div>
                ) : null}
              </div>
            </details>}
          </div>
        )}
        {!historyMode && !emptyShelf && <div className="action-row shelf-commands">
          {view !== 'recent' && !selecting && (
            <button type="button" className="chip" disabled={selectionBusy}
              onClick={() => setSelecting(true)}>{t('批量选择')}</button>
          )}
          <button type="button" className="chip" onClick={() => void checkUpdates()}>
            {checking ? t('取消') : t('检查收藏更新')}
          </button>
        </div>}
        {!historyMode && (
          <div className="shelf-management">
            <AuthorShelf />
            <details ref={management} className="browse-tools">
              <summary>{t('分类与历史管理')}</summary>
              <LibraryManagement history={reading.data?.history} />
            </details>
          </div>
        )}
      </ShelfTools>}

      {!emptyShelf && !historyMode && view !== 'recent' && (categories.length > 0 || category) ? (
        <div className="filter-row shelf-categories">
          <button
            type="button"
            className={`chip ${!category ? 'active' : ''}`}
            onClick={() => navigate(url({ category: '', page: '' }))}
          >
            {t('全部收藏')}
          </button>
          {categories.map((id) => (
            <button
              key={id}
              type="button"
              className={`chip ${category === id ? 'active' : ''}`}
              onClick={() => navigate(url({ category: id, page: '' }))}
            >
              {categoryNames[id] ?? id}
            </button>
          ))}
        </div>
      ) : null}

      <StateView
        loading={view === 'recent' ? updatesFeed.loading : (collection.loading || reading.loading) && !data}
        error={view === 'recent' || data ? undefined : collection.error ?? reading.error}
        empty={false}
      >
        {historyMode ? (
          history.length ? (
            <ul className={'chapter-list ' + (display === 'grid' ? 'history-grid' : '')}>
              {visibleHistory.map((entry) => {
                const work = byKey.get(workIdentityKey({ source: entry.source, id: entry.workId }));
                const workHref = '/work/' + [entry.source, entry.workId].map(encodeURIComponent).join('/');
                const play = entry.nodeType
                  ? ['audio', 'video'].includes(entry.nodeType)
                  : (entry.mediaKind ?? work?.mediaKind) === 'video' || (entry.mediaKind ?? work?.mediaKind) === 'voice';
                const href = entry.chapterId
                  ? (play ? '/watch/' : '/read/') + [entry.source, entry.workId, entry.chapterId].map(encodeURIComponent).join('/')
                  : workHref;
                const rowKey = historyScopeKey(entry);
                return (
                  <li key={rowKey}>
                    <label>
                      <input type="checkbox" disabled={selectionBusy} checked={selected.includes(rowKey)} onChange={() => toggleSelected(rowKey)} />
                      <span>
                        <a href={workHref} onClick={(event) => navigateClick(event, navigate, workHref)}>
                          {entry.workTitle ?? work?.title ?? entry.workId}
                        </a>
                        <small className="chapter-state">
                          {entry.chapterTitle ?? entry.chapterId ?? t('作品')}
                          {entry.page !== null && entry.page !== undefined ? ' · ' + readingPageLabel(entry.page, entry.pageCount) : ''}
                          {entry.position ? ' · ' + Math.floor(entry.position) + t('秒') : ''}
                        </small>
                      </span>
                    </label>
                    <a className="chip" href={href} onClick={(event) => navigateClick(event, navigate, href)}>
                      {play ? t('继续播放') : t('继续阅读')}
                    </a>
                  </li>
                );
              })}
            </ul>
          ) : data?.history.length || filter || historySource || historyCategories ? (
            <div className="action-row">
              <strong>{t('没有结果')}</strong>
              <button className="chip" onClick={() => navigate('/history')}>{t('清除筛选')}</button>
            </div>
          ) : (
            <EmptyState icon={<NavigationIcon name="/history" />} title={t('暂无历史')} detail={t('浏览过的作品会显示在这里。')} />
          )
        ) : view === 'recent' ? (
          <>
            {updates.length > 0 ? (
              <ul className="chapter-list library-updates" ref={updatesList} aria-busy={updatesFeed.refreshing}>
                {updates.map(item => {
                  const play = item.mediaKind === 'video' || item.mediaKind === 'voice';
                  const chapterHref = (play ? '/watch/' : '/read/') +
                    [item.source, item.workId, item.chapterId].map(encodeURIComponent).join('/');
                  const workHref = '/work/' + [item.source, item.workId].map(encodeURIComponent).join('/');
                  return (
                    <li key={updateId(item)}>
                      {item.coverAuthorization && (
                        <div className="library-update-cover">
                          <CoverImage authorization={item.coverAuthorization} className="cover-image" alt="" allowUnblur sourceBlurred={item.coverBlurred} />
                        </div>
                      )}
                      <span>
                        <a href={workHref} onClick={e => navigateClick(e, navigate, workHref)}>
                          <strong dir="auto">{item.workTitle}</strong>
                        </a>
                        <small className="chapter-state">
                          <bdi>{item.chapterTitle}</bdi> · <bdi>{sourceNames[item.source] ?? item.source}</bdi> ·{' '}
                          {new Date(item.updatedAt).toLocaleDateString(language)}
                        </small>
                      </span>
                      <a className="primary-link" href={chapterHref}
                        onClick={e => navigateClick(e, navigate, chapterHref)}>
                        {play ? t('开始播放') : t('开始阅读')}
                      </a>
                    </li>
                  );
                })}
              </ul>
            ) : updatesFeed.error || updatesFeed.refreshing ? null : filter ? (
              <EmptyState title={t('没有结果')} detail={t('可调整筛选条件，或返回上一级继续浏览。')} action={
                <button className="chip" onClick={() => navigate(url({ q: '' }), true)}>{t('清除筛选')}</button>
              } />
            ) : (
              <EmptyState title={t('暂无更新')} detail={t('检查收藏更新后，未读新章节会按时间显示在这里。')} />
            )}
            {updatesFeed.error ? (
              <StatusMessage tone="danger" title={t('无法加载内容')}>
                <p>{errorMessage(updatesFeed.error)}</p>
              </StatusMessage>
            ) : null}
            {updatesFeed.error || updatesFeed.data?.cursor || updatesFeed.refreshing ? (
              <div className="action-row">
                <button className="chip" aria-disabled={updatesFeed.refreshing}
                  onBlur={() => { focusAfterLoad.current = null; }}
                  onClick={() => {
                    if (updatesFeed.refreshing) return;
                    focusAfterLoad.current = updatesFeed.error && !updatesFeed.data?.cursor ? 0 : updates.length;
                    if (updatesFeed.error) updatesFeed.retry();
                    else updatesFeed.more();
                  }}>
                  {t(updatesFeed.refreshing ? '正在加载' : updatesFeed.error ? '重试加载' : '加载更多')}
                </button>
              </div>
            ) : null}
          </>
        ) : (
          <>
            {works.length ? (
              <WorkGrid
                heading="h2"
                selection={selecting ? { keys: selected, toggle: toggleSelected, disabled: selectionBusy, showBlocked, setShowBlocked } : undefined}
                items={works}
                view={display === 'list' ? 'list' : 'grid'}
                navigate={navigate}
              />
            ) : null}
            {unavailable.length ? (
              <ul className="chapter-list">
                {unavailable.map((entry) => (
                  <li key={workIdentityKey({ source: entry.source, id: entry.workId })}>
                    <span>
                      {entry.source} · {entry.workId}
                      {t('（详情暂不可用）')}
                    </span>
                    <CategoryEditor source={entry.source} workId={entry.workId} title={entry.workId} />
                  </li>
                ))}
              </ul>
            ) : null}
            {!emptyShelf && !rows.length && (
              <div className="action-row">
                <strong>{category ? t('此分类暂无作品') : t('没有结果')}</strong>
                <button className="chip" disabled={!prefs.ready} onClick={async () => {
                  navigate(url({ category: '', q: '', page: '' }));
                  if (sourceFilter.length || p.libraryFilterKind !== 'all' || p.libraryFilterDownloaded || p.libraryFilterUnread) {
                    await prefs.save({ libraryFilterKind: 'all', libraryFilterDownloaded: false, libraryFilterUnread: false, libraryFilterSources: [] });
                  }
                }}>{t('清除筛选')}</button>
              </div>
            )}
          </>
        )}
      </StateView>

      {view !== 'recent' && total > 0 ? (
        <nav className="action-row" aria-label={t(historyMode ? '列表分页' : '收藏分页')}>
          <span>
            {total}
            {t(' 项 · 第 ')}
            {page}
            {t(' 页')}
          </span>
          {page > 1 ? (
            <a className="chip" href={url({ page: String(page - 1) })} onClick={(event) => navigateClick(event, navigate, url({ page: String(page - 1) }))}>
              {t('上一页')}
            </a>
          ) : null}
          {page * pageSize < total ? (
            <a className="chip" href={url({ page: String(page + 1) })} onClick={(event) => navigateClick(event, navigate, url({ page: String(page + 1) }))}>
              {t('下一页')}
            </a>
          ) : null}
        </nav>
      ) : null}
      </>}
    </>
  );
}

function SiteFavorites({site,list,navigate,accountVersion}: {
  site: Source; accountVersion: number; list: boolean; navigate: (to:string)=>void;
}) {
  const {source, manifest = {}} = site;
  const folders = (manifest.capabilities as Record<string,unknown> | undefined)?.favoriteFolders === true;
  const [showAccount, setShowAccount] = useState(false);
  const [accountRevision, refreshAccount] = useState(0);
  const account = useSiteAccount(source, Boolean(manifest.account), accountVersion + accountRevision);
  useEffect(() => {
    const close = () => setShowAccount(false);
    const events = ['hp:app-locked', 'hp:session-rotated', 'hp:unauthorized', 'hp:before-navigate', 'pagehide'];
    for (const name of events) window.addEventListener(name, close);
    return () => { for (const name of events) window.removeEventListener(name, close); };
  }, []);
  useBackDismissable(showAccount, () => setShowAccount(false));
  const [needsLogin, setNeedsLogin] = useState(false);
  const base = '/api/v1/sources/' + encodeURIComponent(source);
  const [folder,setFolder] = useState('');
  const [filter,setFilter] = useState('');
  const [revision,reload] = useState(0);
  const [groups,setGroups] = useState<{id:string;name:string}[]>([]);
  const [items,setItems] = useState<ApiWork[]>([]);
  const [next,setNext] = useState<{page:number;cursor?:string}>();
  const [error,setError] = useState('');
  const [busy,setBusy] = useState(false);
  const pending = useRef<AbortController | null>(null);

  const load = useCallback(async (more?:{page:number;cursor?:string}) => {
    pending.current?.abort();
    const controller = new AbortController(), signal = controller.signal;
    pending.current = controller;
    setBusy(true);
    setError('');
    setNeedsLogin(false);
    if (!more) { setItems([]); setNext(undefined); setGroups([]); }
    try {
      if (folders && !more) {
        const result = await request<{items:{id:string;name:string}[]}>(base + '/favorite-folders',{signal});
        signal.throwIfAborted();
        setGroups(result.items);
        if (folder && !result.items.some(row => row.id === folder)) { setFolder(''); return; }
      }
      const page = more?.page ?? 1, params = new URLSearchParams({page:String(page)});
      if (folder) params.set('folder',folder);
      if (more?.cursor) params.set('cursor',more.cursor);
      const result = await request<{items:ApiWork[];hasNext:boolean;cursor?:string}>(base+'/favorites?'+params,{signal});
      signal.throwIfAborted();
      setItems(rows => [...new Map([...(more ? rows : []), ...result.items].map(row => [row.workId,row])).values()]);
      setNext(result.hasNext && (!result.cursor || result.cursor !== more?.cursor) ? {page:page+1,cursor:result.cursor} : undefined);
    } catch (e) {
      if (!signal.aborted) {
        setNeedsLogin(e instanceof ApiError && (e.code === 'LOGIN_REQUIRED' || e.code === 'AUTH' ||
          (e.status === 401 && e.causeCategory === 'source')));
        setError(errorMessage(e));
      }
    }
    finally { if (!signal.aborted) setBusy(false); }
  },[base,folder,folders]);
  useEffect(() => { void load(); return () => pending.current?.abort(); },[load,revision,accountVersion]);
  const visible = items.filter(row => row.title.toLocaleLowerCase().includes(filter.trim().toLocaleLowerCase()));
  return <section>
    <div className="action-row">
      {manifest.account ? <button type="button" className="chip" onClick={() => setShowAccount(true)}>
        {needsLogin ? t('登录') : account.label}
      </button> : needsLogin ? <a href="/sources" className="chip"
        onClick={event => navigateClick(event, navigate, '/sources')}>{t('站点管理')}</a> : null}
      {folders && <select aria-label={t('全部收藏')} value={folder} onChange={e => setFolder(e.target.value)}>
        <option value="">{t('全部收藏')}</option>
        {groups.map(row => <option key={row.id} value={row.id}>{row.name}</option>)}
      </select>}
      <input type="search" aria-label={t('搜索已加载的收藏')} placeholder={t('搜索已加载的收藏')}
        value={filter} onChange={e => setFilter(e.target.value)} />
      <button className="chip" disabled={busy} onClick={() => reload(n => n+1)}>{t('刷新')}</button>
    </div>
    {showAccount && <SourceAccountSheet source={source} manifest={manifest} account={account}
      onClose={() => setShowAccount(false)} onRefresh={() => refreshAccount(v => v+1)}
      onUpdated={() => { setShowAccount(false); refreshAccount(v => v+1); reload(n => n+1); }}/>}
    <WorkGrid items={visible} view={list ? 'list' : 'grid'} navigate={navigate}/>
    {busy ? <progress/> : error ? <p role="alert">{error}<button className="chip" onClick={() => void load(next)}>{t('重试')}</button></p>
      : <>{!visible.length && <p>{t('暂无内容')}</p>}{next && <button className="chip" onClick={() => void load(next)}>{t('加载更多')}</button>}</>}
  </section>;
}
