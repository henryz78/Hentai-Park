import { useEffect, useMemo, useState } from 'react';
import { AdaptiveSheet, EmptyState, StatusMessage, showToast } from '@hentai-park/design-system';
import { ApiError, expiredCursor, allPages, api, type ApiWork, type RankingItem, type Source } from './api.js';
import { DiscoveryTitle } from './discovery-translation.js';
import { useChoiceLabel } from './language-tools.js';
import { categoryLabels } from './browse-ui.js';
import { CoverImage } from './cover-image.js';
import {
  detailPreferenceKey,
  preferenceKey,
  rankingDetailChoices,
  rankingSearchChoices,
  rankingTarget,
  RankingSearchPicker,
  searchDestination,
} from './ranking-search.js';
import { usePreferences } from './preferences.js';
import { PageLoading } from './page-ui.js';
import { pluginText, t } from './i18n.js';

const SECTION_ORDER = ['market', 'site'] as const;
const KIND_ORDER = ['work', 'actress', 'genre', 'seller'] as const;

type BoardEntry = {
  source: Source;
  sourceKey: string;
  sourceName: string;
  key: string;
  id: string;
  label: string;
  metric: string;
  category: string;
  section: string;
  kind: string;
  opensWork: boolean;
};

function message(error: unknown) {
  return error instanceof ApiError
    ? (error.code ? error.code + '：' : '') + error.message
    : error instanceof Error
      ? error.message
      : t('请求失败');
}

const rankingCache = new Map<string, unknown>();
function useRankingQuery<T>(load: (signal: AbortSignal) => Promise<T>, identity: string) {
  const [state, setState] = useState<{ data?: T; loading: boolean; error?: unknown }>(() => ({
    data: rankingCache.get(identity) as T | undefined,
    loading: !rankingCache.has(identity),
  }));
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    const control = new AbortController();
    const cached = rankingCache.get(identity) as T | undefined;
    setState({ data: cached, loading: cached === undefined });
    void load(control.signal)
      .then((data) => {
        rankingCache.set(identity, data);
        while (rankingCache.size > 128) rankingCache.delete(rankingCache.keys().next().value!);
        if (!control.signal.aborted) setState({ data, loading: false });
      })
      .catch((error) => {
        if (!control.signal.aborted) setState((previous) => ({ data: cached ?? previous.data, error, loading: false }));
      });
    return () => control.abort();
  }, [identity, attempt]);
  return { ...state, retry: () => setAttempt((value) => value + 1) };
}

function jump(event: React.MouseEvent, href: string, navigate: (to: string) => void) {
  if (event.button === 0 && !event.ctrlKey && !event.metaKey && !event.shiftKey && !event.altKey) {
    event.preventDefault();
    navigate(href);
  }
}

function normalizeIdentity(value: string) {
  return value.toLowerCase().replace(/[\s_\-:：/\\.,，。!?！？()（）[\]【】]/g, '');
}

function sectionLabel(section: string) {
  return section === 'market' ? t('市场排行榜') : t('站点排行榜');
}

function kindLabel(kind: string) {
  if (kind === 'actress') return t('女优榜');
  if (kind === 'genre') return t('分类榜');
  if (kind === 'seller') return t('卖家榜');
  return t('作品榜');
}

function externalHref(url: string | undefined) {
  try {
    const value = new URL(url ?? '');
    return value.protocol === 'https:' && !value.username && !value.password ? value.href : undefined;
  } catch {
    return undefined;
  }
}

function ExternalLinkIcon() {
  return (
    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6" />
      <polyline points="15 3 21 3 21 9" />
      <line x1="10" y1="14" x2="21" y2="3" />
    </svg>
  );
}

function EyeIcon({ visible }: { visible: boolean }) {
  return visible ? (
    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z" />
      <circle cx="12" cy="12" r="3" />
    </svg>
  ) : (
    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d="M17.94 17.94A10.07 10.07 0 0 1 12 20c-7 0-11-8-11-8a18.45 18.45 0 0 1 5.06-5.94M9.9 4.24A9.12 9.12 0 0 1 12 4c7 0 11 8 11 8a18.5 18.5 0 0 1-2.16 3.19" />
      <line x1="1" y1="1" x2="23" y2="23" />
    </svg>
  );
}

function SettingsIcon() {
  return (
    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <circle cx="12" cy="12" r="3" />
      <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
    </svg>
  );
}

function RefreshIcon() {
  return (
    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <polyline points="23 4 23 10 17 10" />
      <path d="M20.49 15a9 9 0 1 1-2.12-9.36L23 10" />
    </svg>
  );
}

function buildUrl(source: string, board: string, category?: string, options?: Record<string, unknown>, cursor?: string) {
  const q = new URLSearchParams();
  q.set('source', source);
  q.set('board', board);
  if (category) q.set('category', category);
  if (options && Object.keys(options).length > 0) q.set('options', JSON.stringify(options));
  if (cursor) q.set('cursor', cursor);
  return '/rankings?' + q.toString();
}

function chooseBoard(
  boards: BoardEntry[],
  category: string,
  section?: string,
  kind?: string,
  preferredId?: string,
): BoardEntry | undefined {
  const inCat = boards.filter((b) => b.category === category);
  const pool = inCat.length ? inCat : boards;
  if (!pool.length) return undefined;
  const sections = SECTION_ORDER.filter((s) => pool.some((b) => b.section === s));
  const activeSec = section && sections.includes(section as (typeof SECTION_ORDER)[number]) ? section : sections[0];
  const inSec = pool.filter((b) => b.section === activeSec);
  const kinds = KIND_ORDER.filter((k) => inSec.some((b) => b.kind === k));
  const activeKind = kind && kinds.includes(kind as (typeof KIND_ORDER)[number]) ? kind : kinds[0];
  const matching = inSec.filter((b) => b.kind === activeKind);
  return (preferredId ? matching.find((b) => b.id === preferredId) : undefined) ?? matching[0];
}

export function RankingsPage({ search, navigate }: { search: string; navigate: (to: string) => void }) {
  const params = new URLSearchParams(search);
  const categoryParam = params.get('category') ?? '';
  const sourceParam = params.get('source') ?? '';
  const boardParam = params.get('board') ?? '';
  const cursorParam = params.get('cursor') ?? '';
  const rawOptions = params.get('options') ?? '';

  let parsedOptions: Record<string, unknown> = {};
  let optionError = '';
  try {
    if (rawOptions) {
      const value: unknown = JSON.parse(rawOptions);
      if (!value || typeof value !== 'object' || Array.isArray(value)) throw Error('invalid');
      parsedOptions = value as Record<string, unknown>;
    }
  } catch {
    optionError = t('URL 中的榜单选项无效，请重新选择条件。');
  }

  const prefs = usePreferences();
  const [revision, setRevision] = useState(0);
  const [showBlocked, setShowBlocked] = useState(false);
  const [configOpen, setConfigOpen] = useState(false);
  const [expandedKeys, setExpandedKeys] = useState<Set<string>>(() => new Set());
  const [extraPages, setExtraPages] = useState<RankingItem[]>([]);
  const [nextCursor, setNextCursor] = useState<string | null>(null);
  const [loadingMore, setLoadingMore] = useState(false);
  const [loadMoreError, setLoadMoreError] = useState('');
  const [resolving, setResolving] = useState<{ item: RankingItem; category: string; origin: string; pinned?: string } | null>(null);

  useEffect(() => {
    const changed = () => setRevision((value) => value + 1);
    window.addEventListener('hp:server-update', changed);
    return () => window.removeEventListener('hp:server-update', changed);
  }, []);

  const sources = useRankingQuery(() => allPages(api.sources), 'sources:' + revision);

  const allBoards = useMemo<BoardEntry[]>(() => {
    const commercial: BoardEntry[] = [];
    const community: BoardEntry[] = [];
    for (const src of sources.data ?? []) {
      if (src.installed === false || !src.enabled || !Array.isArray(src.manifest?.rankings)) continue;
      const manifest = src.manifest ?? {};
      const sourceName = pluginText(manifest, String(manifest.name ?? src.source));
      const defaultCategory = String(manifest.category ?? '');
      const rankingOnly = manifest.rankingOnly === true;
      for (const raw of manifest.rankings as Array<Record<string, unknown>>) {
        const key = typeof raw.key === 'string' ? raw.key : '';
        if (!key) continue;
        const category = typeof raw.category === 'string' && raw.category ? raw.category : defaultCategory;
        const section = typeof raw.section === 'string' && raw.section ? raw.section : (rankingOnly ? 'market' : 'site');
        const kind = typeof raw.kind === 'string' && raw.kind ? raw.kind : 'work';
        if (!(SECTION_ORDER as readonly string[]).includes(section) || !(KIND_ORDER as readonly string[]).includes(kind)) continue;
        const label = pluginText(manifest, typeof raw.label === 'string' && raw.label ? raw.label : key);
        const metric = typeof raw.metric === 'string' ? pluginText(manifest, raw.metric) : '';
        const feed = typeof raw.feed === 'string' ? raw.feed : '';
        const entry: BoardEntry = {
          source: src,
          sourceKey: src.source,
          sourceName,
          key,
          id: `${src.source}:${key}`,
          label,
          metric,
          category,
          section,
          kind,
          opensWork: kind === 'work' && feed.length > 0,
        };
        if (section === 'market') commercial.push(entry);
        else community.push(entry);
      }
    }
    return [...commercial, ...community];
  }, [sources.data]);

  const categories = useMemo(() => {
    const order = Array.isArray(prefs.settings.domainOrder) ? (prefs.settings.domainOrder as string[]) : [];
    const seen = new Set<string>();
    const list: string[] = [];
    for (const cat of [...order, ...allBoards.map((b) => b.category)]) {
      if (cat && !seen.has(cat) && allBoards.some((b) => b.category === cat)) {
        seen.add(cat);
        list.push(cat);
      }
    }
    return list;
  }, [allBoards, prefs.settings.domainOrder]);

  const matchedBoard = useMemo(() => {
    if (sourceParam && boardParam) {
      return allBoards.find((b) => b.sourceKey === sourceParam && b.key === boardParam);
    }
    if (!categories.length) return undefined;
    const savedSel = (prefs.settings.rankingSelection as Record<string, unknown> | undefined) ?? {};
    const savedCat = typeof savedSel.category === 'string' ? savedSel.category : '';
    const startCat =
      categoryParam && categories.includes(categoryParam)
        ? categoryParam
        : savedCat && categories.includes(savedCat)
          ? savedCat
          : categories[0];
    return chooseBoard(
      allBoards,
      startCat,
      typeof savedSel.section === 'string' ? savedSel.section : undefined,
      typeof savedSel.kind === 'string' ? savedSel.kind : undefined,
      typeof savedSel.selected === 'string' ? savedSel.selected : undefined,
    );
  }, [allBoards, categories, sourceParam, boardParam, categoryParam, prefs.settings.rankingSelection]);

  const activeSource = sourceParam || matchedBoard?.sourceKey || '';
  const activeBoardKey = boardParam || matchedBoard?.key || '';
  const activeBoard = matchedBoard;
  const activeCategory = activeBoard?.category || categoryParam || '';

  const searchSites = useMemo(
    () => (activeCategory ? rankingSearchChoices(sources.data ?? [], activeCategory, prefs.settings.homeSourceOrder) : []),
    [sources.data, activeCategory, prefs.settings.homeSourceOrder],
  );
  const searchTarget = rankingTarget(prefs.settings[preferenceKey(activeCategory)], searchSites);
  const detailSites = useMemo(
    () => (activeCategory ? rankingDetailChoices(sources.data ?? [], activeCategory, activeSource) : []),
    [sources.data, activeCategory, activeSource],
  );
  const detailPrefRaw = activeCategory ? prefs.settings[detailPreferenceKey(activeCategory)] : '';
  const detailPref = typeof detailPrefRaw === 'string' && detailSites.some((s) => s.source === detailPrefRaw) ? detailPrefRaw : '';

  const optionState = useRankingQuery(
    (signal) => (activeSource && activeBoardKey ? api.rankingOptions(activeSource, activeBoardKey, signal) : Promise.resolve(null)),
    JSON.stringify(['options', activeSource, activeBoardKey, revision]),
  );

  const choiceLabel = useChoiceLabel(optionState.data?.items.length ? activeSource : '');
  const effectiveOptions = useMemo(() => {
    const defs = optionState.data?.items ?? [];
    if (!defs.length) return parsedOptions;
    const merged: Record<string, unknown> = { ...parsedOptions };
    for (const def of defs) {
      if (merged[def.key] === undefined && def.default !== undefined) {
        merged[def.key] = def.default;
      }
    }
    return merged;
  }, [optionState.data, parsedOptions]);

  const resultsIdentity = JSON.stringify(['rows', activeSource, activeBoardKey, rawOptions, cursorParam, revision]);
  const results = useRankingQuery(
    (signal) =>
      activeSource && activeBoardKey && !optionError
        ? api.rankings(
            {
              source: activeSource,
              board: activeBoardKey,
              options: rawOptions || undefined,
              cursor: cursorParam || undefined,
              limit: 24,
            },
            signal,
          )
        : Promise.resolve(null),
    resultsIdentity,
  );

  useEffect(() => {
    if (cursorParam && expiredCursor(results.error)) {
      navigate(buildUrl(activeSource, activeBoardKey, activeCategory || undefined, parsedOptions));
    }
  }, [cursorParam, results.error]);

  useEffect(() => {
    setExtraPages([]);
    setNextCursor(results.data?.page.nextCursor ?? null);
    setLoadingMore(false);
    setLoadMoreError('');
    setExpandedKeys(new Set());
  }, [resultsIdentity, results.data]);

  const allItems = useMemo(() => {
    const base = results.data?.items ?? [];
    if (!extraPages.length) return base;
    return [...base, ...extraPages];
  }, [results.data, extraPages]);

  const visibleItems = useMemo(
    () => (showBlocked ? allItems : allItems.filter((item) => !item.blocked)),
    [allItems, showBlocked],
  );
  const hiddenCount = Math.max(0, allItems.length - visibleItems.length);

  const selectBoard = (entry: BoardEntry) => {
    if (prefs.ready) {
      void prefs.save({
        rankingSelection: {
          category: entry.category,
          section: entry.section,
          kind: entry.kind,
          selected: entry.id,
        },
      });
    }
    navigate(buildUrl(entry.sourceKey, entry.key, entry.category));
  };

  const applyOptionChange = (nextOptions: Record<string, unknown>) => {
    if (!activeSource || !activeBoardKey) return;
    navigate(buildUrl(activeSource, activeBoardKey, activeCategory || undefined, nextOptions));
  };

  const loadMore = async () => {
    if (!nextCursor || loadingMore || !activeSource || !activeBoardKey) return;
    setLoadingMore(true);
    setLoadMoreError('');
    try {
      const page = await api.rankings({
        source: activeSource,
        board: activeBoardKey,
        options: rawOptions || undefined,
        cursor: nextCursor,
        limit: 24,
      });
      setExtraPages((prev) => [...prev, ...page.items]);
      setNextCursor(page.page.nextCursor ?? null);
    } catch (error) {
      if (expiredCursor(error)) {
        setNextCursor(null);
        if (cursorParam) navigate(buildUrl(activeSource, activeBoardKey, activeCategory || undefined, parsedOptions));
        else setRevision(n => n + 1);
      } else setLoadMoreError(message(error));
    } finally {
      setLoadingMore(false);
    }
  };

  const inCategory = activeBoard ? allBoards.filter((b) => b.category === activeBoard.category) : [];
  const availableSections = SECTION_ORDER.filter((s) => inCategory.some((b) => b.section === s));
  const inSection = activeBoard ? inCategory.filter((b) => b.section === activeBoard.section) : [];
  const availableKinds = KIND_ORDER.filter((k) => inSection.some((b) => b.kind === k));
  const matchingBoards = activeBoard ? inSection.filter((b) => b.kind === activeBoard.kind) : [];

  const ownCaps = (activeBoard?.source.manifest?.capabilities as Record<string, unknown> | undefined) ?? {};
  const ownCanDetail = Boolean(ownCaps.detail === true || ownCaps.metadataDetail === true);

  return (
    <div className="rankings-page">
      <section className="page-header">
        <div>
          <h1>{t('排行榜')}</h1>
        </div>
        {allBoards.length > 0 && <div className="page-header-actions">
          <button
            type="button"
            className={`chip icon-chip ${showBlocked ? 'active' : ''}`}
            aria-label={t(showBlocked ? '隐藏已屏蔽内容' : '显示已屏蔽内容')}
            title={t(showBlocked ? '隐藏已屏蔽内容' : '显示已屏蔽内容')}
            aria-pressed={showBlocked}
            onClick={() => {
              const next = !showBlocked;
              setShowBlocked(next);
              showToast(t(next ? '已显示屏蔽内容' : '已隐藏屏蔽内容'));
            }}
          >
            <EyeIcon visible={showBlocked} />
          </button>
          <button
            type="button"
            className="chip icon-chip"
            aria-label={t('刷新')}
            title={t('刷新')}
            onClick={() => {
              rankingCache.delete(resultsIdentity);
              setRevision((v) => v + 1);
            }}
          >
            <RefreshIcon />
          </button>
          <button
            type="button"
            className="chip icon-chip"
            aria-label={t('排行榜配置')}
            title={t('排行榜配置')}
            disabled={!categories.length}
            onClick={() => setConfigOpen(true)}
          >
            <SettingsIcon />
          </button>
        </div>}
      </section>

      {sources.error ? (
        <StatusMessage tone="danger" title={t('榜单站点读取失败')}>
          {message(sources.error)}
          <button type="button" className="chip" onClick={sources.retry}>
            {t('重试站点')}
          </button>
        </StatusMessage>
      ) : null}

      {!sources.loading && !sources.error && allBoards.length === 0 ? (
        <EmptyState
          title={t('暂无可用排行榜')}
          detail={t('在站点管理中启用或安装站点')}
          action={
            <a className="chip" href="/sources" onClick={(event) => jump(event, '/sources', navigate)}>
              {t('站点管理')}
            </a>
          }
        />
      ) : null}

      {activeBoard ? (
        <section className="ranking-controls" aria-label={t('榜单条件')}>
          <label className="ranking-field">
            <span>{t('分类')}</span>
            <select
              aria-label={t('分类')}
              value={activeBoard.category}
              onChange={(event) => {
                const next = chooseBoard(allBoards, event.target.value);
                if (next) selectBoard(next);
              }}
            >
              {categories.map((cat) => (
                <option key={cat} value={cat}>
                  {t(categoryLabels[cat] ?? cat)}
                </option>
              ))}
            </select>
          </label>

          <label className="ranking-field">
            <span>{t('来源')}</span>
            <select
              aria-label={t('来源')}
              value={activeBoard.section}
              onChange={(event) => {
                const next = chooseBoard(allBoards, activeBoard.category, event.target.value);
                if (next) selectBoard(next);
              }}
            >
              {availableSections.map((sec) => (
                <option key={sec} value={sec}>
                  {sectionLabel(sec)}
                </option>
              ))}
            </select>
          </label>

          <label className="ranking-field">
            <span>{t('类型')}</span>
            <select
              aria-label={t('类型')}
              value={activeBoard.kind}
              onChange={(event) => {
                const next = chooseBoard(allBoards, activeBoard.category, activeBoard.section, event.target.value);
                if (next) selectBoard(next);
              }}
            >
              {availableKinds.map((kind) => (
                <option key={kind} value={kind}>
                  {kindLabel(kind)}
                </option>
              ))}
            </select>
          </label>

          <label className="ranking-field">
            <span>{t('榜单')}</span>
            <select
              aria-label={t('榜单')}
              value={activeBoard.id}
              onChange={(event) => {
                const next = matchingBoards.find((b) => b.id === event.target.value);
                if (next) selectBoard(next);
              }}
            >
              {matchingBoards.map((entry) => (
                <option key={entry.id} value={entry.id}>
                  {entry.sourceName + ' · ' + entry.label}
                </option>
              ))}
            </select>
          </label>

          {(optionState.data?.items ?? []).map((item) => {
            if (item.type === 'multi') {
              const selectedList = Array.isArray(effectiveOptions[item.key])
                ? (effectiveOptions[item.key] as Array<string | number | boolean>)
                : [];
              return (
                <div key={item.key} className="ranking-multi-option">
                  <span className="ranking-field-label">{item.label}</span>
                  <div className="multi-pill-group">
                    {item.values.map((choice) => {
                      const active = selectedList.some((v) => String(v) === String(choice.value));
                      return (
                        <button
                          key={String(choice.value)}
                          type="button"
                          className={`chip ${active ? 'active' : ''}`}
                          aria-pressed={active}
                          onClick={() => {
                            const nextList = active
                              ? selectedList.filter((v) => String(v) !== String(choice.value))
                              : [...selectedList, choice.value];
                            applyOptionChange({ ...effectiveOptions, [item.key]: nextList });
                          }}
                        >
                          {choiceLabel(item.key, choice.label)}
                        </button>
                      );
                    })}
                  </div>
                </div>
              );
            }
            return (
              <label key={item.key} className="ranking-field">
                <span>{item.label}</span>
                <select
                  aria-label={t('榜单选项：') + item.label}
                  value={String(effectiveOptions[item.key] ?? item.default ?? '')}
                  onChange={(event) => {
                    const selected = item.values.find((v) => String(v.value) === event.target.value);
                    const next = { ...effectiveOptions };
                    if (selected) next[item.key] = selected.value;
                    else delete next[item.key];
                    applyOptionChange(next);
                  }}
                >
                  {item.values.map((choice) => (
                    <option key={String(choice.value)} value={String(choice.value)}>
                      {choiceLabel(item.key, choice.label)}
                    </option>
                  ))}
                </select>
              </label>
            );
          })}

          {optionState.loading ? <p role="status" className="ranking-status-note">{t('正在加载榜单选项')}</p> : null}
          {optionState.error ? (
            <StatusMessage tone="danger" title={t('榜单选项读取失败')}>
              {message(optionState.error)}
              <button className="chip" type="button" onClick={optionState.retry}>
                {t('重试榜单选项')}
              </button>
            </StatusMessage>
          ) : null}
        </section>
      ) : null}

      {activeBoard ? (
        <div className="ranking-meta-bar">
          <span className="ranking-metric">{activeBoard.metric}</span>
          {activeCategory ? <RankingSearchPicker category={activeCategory} sites={searchSites} /> : null}
        </div>
      ) : null}

      {optionError ? (
        <StatusMessage tone="danger" title={t('榜单条件无效')}>
          {optionError}
        </StatusMessage>
      ) : null}

      {hiddenCount > 0 && !showBlocked ? (
        <p className="ranking-hidden-notice">
          {t('（已屏蔽 {value0} 部）').replace('{value0}', String(hiddenCount))}
        </p>
      ) : null}

      {results.loading && activeSource && activeBoardKey && visibleItems.length === 0 ? (
        <PageLoading label={t('正在加载榜单')} />
      ) : null}

      {results.error ? (
        <StatusMessage tone="danger" title={t('榜单读取失败')}>
          {message(results.error)}
          <button type="button" className="chip" onClick={results.retry}>
            {t('重试榜单')}
          </button>
        </StatusMessage>
      ) : null}

      {visibleItems.length > 0 ? (
        <div className="ranking-list" aria-label={t('榜单结果')}>
          {visibleItems.map((item, index) => {
            const rowKey = JSON.stringify([item.source, item.kind, item.workId ?? item.url ?? item.keyword ?? item.title, index]);
            const expanded = expandedKeys.has(rowKey);
            const original = externalHref(item.url);
            const useOwnDetail = (!detailPref || detailPref === item.source) && ownCanDetail && Boolean(item.workId);
            const directDetailHref =
              item.kind === 'work' && useOwnDetail
                ? '/work/' + [item.source, item.workId!].map(encodeURIComponent).join('/')
                : undefined;
            const hasDetail = item.kind === 'work' && (Boolean(directDetailHref) || detailSites.length > 0);
            const searchHref =
              item.kind === 'seller' || activeBoard?.opensWork
                ? undefined
                : prefs.ready && activeBoard && !sources.loading && !sources.error
                  ? searchDestination(item.keyword ?? item.title, searchTarget, true)
                  : undefined;

            const openCrossDetail = () =>
              setResolving({
                item,
                category: activeCategory,
                origin: item.source,
                pinned: detailPref || undefined,
              });

            const toggleExpand = () =>
              setExpandedKeys((prev) => {
                const next = new Set(prev);
                if (next.has(rowKey)) next.delete(rowKey);
                else next.add(rowKey);
                return next;
              });

            return (
              <article className="ranking-row" key={rowKey}>
                <div className="ranking-rank" aria-label={t('第 {rank} 名').replace('{rank}', String(item.rank))}>
                  {item.rank}
                </div>
                <div className="ranking-body">
                  <div className="ranking-main">
                    {item.coverAuthorization ? (
                      directDetailHref ? (
                        <a
                          href={directDetailHref}
                          className={`ranking-cover ${activeCategory === 'jav' ? 'is-jav' : ''}`}
                          onClick={(e) => jump(e, directDetailHref, navigate)}
                          aria-label={item.title}
                        >
                          <CoverImage authorization={item.coverAuthorization} alt="" className="ranking-cover-img" allowUnblur={!item.coverBlurred} />
                        </a>
                      ) : hasDetail ? (
                        <button
                          type="button"
                          className={`ranking-cover ${activeCategory === 'jav' ? 'is-jav' : ''}`}
                          onClick={openCrossDetail}
                          aria-label={item.title}
                        >
                          <CoverImage authorization={item.coverAuthorization} alt="" className="ranking-cover-img" allowUnblur={!item.coverBlurred} />
                        </button>
                      ) : (
                        <div className={`ranking-cover ${activeCategory === 'jav' ? 'is-jav' : ''}`}>
                          <CoverImage authorization={item.coverAuthorization} alt={item.title} className="ranking-cover-img" allowUnblur={!item.coverBlurred} />
                        </div>
                      )
                    ) : null}

                    <div className="ranking-info-top">
                      <div className={`ranking-text ${expanded ? 'is-expanded' : ''}`} onClick={toggleExpand}>
                        <h3 className="ranking-title">
                          {item.kind === 'work' || item.kind === 'genre' ? <DiscoveryTitle text={item.title} /> : item.title}
                        </h3>
                        {item.subtitle ? <p className="ranking-subtitle">{item.subtitle}</p> : null}
                        {typeof item.workCount === 'number' ? (
                          <p className="ranking-meta">{t('作品数：{count}').replace('{count}', String(item.workCount))}</p>
                        ) : null}
                      </div>
                      {original ? (
                        <a
                          className="ranking-external"
                          href={original}
                          target="_blank"
                          rel="noopener noreferrer"
                          aria-label={t('打开原站')}
                          title={t('打开原站')}
                        >
                          <ExternalLinkIcon />
                        </a>
                      ) : null}
                    </div>

                    {hasDetail || searchHref ? (
                      <div className="ranking-actions">
                        {directDetailHref ? (
                          <a
                            className="ranking-action"
                            href={directDetailHref}
                            onClick={(e) => jump(e, directDetailHref, navigate)}
                          >
                            {t('详情')}
                          </a>
                        ) : hasDetail ? (
                          <button type="button" className="ranking-action" onClick={openCrossDetail}>
                            {t('详情')}
                          </button>
                        ) : null}
                        {searchHref ? (
                          <a
                            className="ranking-action"
                            href={searchHref}
                            onClick={(e) => jump(e, searchHref, navigate)}
                          >
                            {t('搜索')}
                          </a>
                        ) : null}
                      </div>
                    ) : null}
                  </div>
                </div>
              </article>
            );
          })}
        </div>
      ) : results.data && !results.loading ? (
        <EmptyState title={t('暂无可用排行榜')} detail={t('当前条件没有返回条目，可修改条件重试。')} />
      ) : null}

      {loadMoreError ? (
        <StatusMessage tone="danger" title={t('榜单读取失败')}>
          {loadMoreError}
          <button type="button" className="chip" onClick={() => void loadMore()}>
            {t('重试榜单')}
          </button>
        </StatusMessage>
      ) : null}

      <nav className="ranking-footer" aria-label={t('榜单分页')}>
        {cursorParam ? (
          <a
            className="chip"
            href={buildUrl(activeSource, activeBoardKey, activeCategory || undefined, parsedOptions)}
            onClick={(event) => jump(event, buildUrl(activeSource, activeBoardKey, activeCategory || undefined, parsedOptions), navigate)}
          >
            {t('返回榜单首页')}
          </a>
        ) : null}
        {nextCursor ? (
          <button type="button" className="ranking-action ranking-load-more" disabled={loadingMore} onClick={() => void loadMore()}>
            {loadingMore ? t('正在加载') : t('加载更多')}
          </button>
        ) : null}
      </nav>

      <AdaptiveSheet open={configOpen} title={t('排行榜配置')} onClose={() => setConfigOpen(false)}>
        <div className="ranking-config-groups">
          {categories.map((cat) => {
            const originForCat = allBoards.some((b) => b.sourceKey === activeSource && b.category === cat)
              ? activeSource
              : undefined;
            const dSites = rankingDetailChoices(sources.data ?? [], cat, originForCat);
            const sSites = rankingSearchChoices(sources.data ?? [], cat, prefs.settings.homeSourceOrder);
            const dKey = detailPreferenceKey(cat);
            const sKey = preferenceKey(cat);
            const dVal = typeof prefs.settings[dKey] === 'string' && dSites.some((s) => s.source === prefs.settings[dKey])
              ? String(prefs.settings[dKey])
              : '';
            const sRaw = prefs.settings[sKey];
            const sVal = sRaw === '$first' || sSites.some((s) => s.source === sRaw) ? String(sRaw) : '';
            return (
              <section key={cat} className="ranking-config-group">
                <h3>{t(categoryLabels[cat] ?? cat)}</h3>
                <div className="ranking-config-card">
                  <label className="ranking-config-row">
                    <span>{t('详情站点')}</span>
                    <select
                      value={dVal}
                      disabled={!prefs.ready || prefs.busy}
                      onChange={(e) => void prefs.save({ [dKey]: e.target.value })}
                    >
                      <option value="">{t('源站优先')}</option>
                      {dSites.map((s) => (
                        <option key={s.source} value={s.source}>
                          {pluginText(s.manifest ?? {}, String(s.manifest?.name ?? s.source))}
                        </option>
                      ))}
                    </select>
                  </label>
                  <label className="ranking-config-row">
                    <span>{t('搜索站点')}</span>
                    <select
                      value={sVal}
                      disabled={!prefs.ready || prefs.busy}
                      onChange={(e) => void prefs.save({ [sKey]: e.target.value })}
                    >
                      <option value="">{t('全部')}</option>
                      <option value="$first">{t('域首选项')}</option>
                      {sSites.map((s) => (
                        <option key={s.source} value={s.source}>
                          {pluginText(s.manifest ?? {}, String(s.manifest?.name ?? s.source))}
                        </option>
                      ))}
                    </select>
                  </label>
                </div>
              </section>
            );
          })}
        </div>
      </AdaptiveSheet>

      {resolving ? (
        <RankingDetailSheet
          item={resolving.item}
          category={resolving.category}
          origin={resolving.origin}
          pinned={resolving.pinned}
          candidates={rankingDetailChoices(sources.data ?? [], resolving.category, resolving.origin)}
          navigate={navigate}
          onClose={() => setResolving(null)}
        />
      ) : null}
    </div>
  );
}

function RankingDetailSheet({
  item,
  category,
  origin,
  pinned,
  candidates,
  navigate,
  onClose,
}: {
  item: RankingItem;
  category: string;
  origin: string;
  pinned?: string;
  candidates: Source[];
  navigate: (to: string) => void;
  onClose: () => void;
}) {
  const ordered = useMemo(
    () => [...candidates.filter((s) => s.source === origin), ...candidates.filter((s) => s.source !== origin)],
    [candidates, origin],
  );
  const [selectedSource, setSelectedSource] = useState(() => pinned ?? ordered[0]?.source ?? '');
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [rows, setRows] = useState<ApiWork[]>([]);
  const [attempt, setAttempt] = useState(0);

  const keyword = (item.keyword?.trim() || item.title).trim();

  useEffect(() => {
    const target = ordered.find((s) => s.source === selectedSource);
    if (!target) {
      setLoading(false);
      setRows([]);
      return;
    }
    const caps = (target.manifest?.capabilities as Record<string, unknown> | undefined) ?? {};
    if (target.source === origin && item.workId && (caps.detail === true || caps.metadataDetail === true)) {
      onClose();
      navigate('/work/' + [target.source, item.workId].map(encodeURIComponent).join('/'));
      return;
    }
    const control = new AbortController();
    setLoading(true);
    setError('');
    setRows([]);
    const useMeta = caps.metadataDetail === true && caps.metadataSearch === true;
    void api
      .search(
        {
          query: keyword,
          scope: useMeta ? 'metadata' : 'all',
          source: target.source,
          category: useMeta ? category : undefined,
          limit: 20,
        },
        control.signal,
      )
      .then((res) => {
        if (control.signal.aborted) return;
        const found = res.items ?? [];
        const titleKey = normalizeIdentity(item.title);
        const queryKey = normalizeIdentity(keyword);
        const exact = found.filter(
          (w) =>
            (titleKey && normalizeIdentity(w.title) === titleKey) ||
            (queryKey && (normalizeIdentity(w.workId) === queryKey || normalizeIdentity(String(w.workCode ?? '')) === queryKey)),
        );
        if (exact.length === 1) {
          onClose();
          navigate('/work/' + [exact[0].source, exact[0].workId].map(encodeURIComponent).join('/'));
          return;
        }
        if (found.length === 0 && !pinned) {
          const idx = ordered.findIndex((s) => s.source === target.source);
          if (idx >= 0 && idx + 1 < ordered.length) {
            setSelectedSource(ordered[idx + 1].source);
            return;
          }
        }
        setRows(found);
        setLoading(false);
      })
      .catch((err) => {
        if (!control.signal.aborted) {
          setError(message(err));
          setLoading(false);
        }
      });
    return () => control.abort();
  }, [selectedSource, attempt, ordered, origin, item, keyword, category, pinned, navigate, onClose]);

  return (
    <AdaptiveSheet open title={t('作品资料')} onClose={onClose}>
      <div className="ranking-detail-sheet">
        <h3 className="ranking-detail-title"><DiscoveryTitle text={item.title} /></h3>
        {loading ? (
          <PageLoading label={t('正在加载')} />
        ) : error ? (
          <StatusMessage tone="danger" title={t('请求失败')}>
            {error}
            <button type="button" className="chip" onClick={() => setAttempt((v) => v + 1)}>
              {t('重试')}
            </button>
          </StatusMessage>
        ) : rows.length === 0 ? (
          <EmptyState title={t('未找到作品资料')} detail={t('可更换关键词或资料来源')} />
        ) : (
          <div className="ranking-detail-candidates">
            <p className="ranking-field-label">{t('选择作品')}</p>
            <ul className="settings-list">
              {rows.map((cand) => {
                const href = '/work/' + [cand.source, cand.workId].map(encodeURIComponent).join('/');
                return (
                  <li key={`${cand.source}:${cand.workId}`}>
                    <a
                      href={href}
                      onClick={(e) => {
                        onClose();
                        jump(e, href, navigate);
                      }}
                    >
                      <div>
                        <strong><DiscoveryTitle text={cand.title} /></strong>
                        <small>{cand.workCode || cand.workId}</small>
                      </div>
                    </a>
                  </li>
                );
              })}
            </ul>
          </div>
        )}
        {!pinned && ordered.length > 1 ? (
          <div className="ranking-detail-alts">
            {ordered
              .filter((s) => s.source !== selectedSource)
              .map((s) => (
                <button
                  key={s.source}
                  type="button"
                  className="ranking-action"
                  onClick={() => setSelectedSource(s.source)}
                >
                  {pluginText(s.manifest ?? {}, String(s.manifest?.name ?? s.source))}
                </button>
              ))}
          </div>
        ) : null}
      </div>
    </AdaptiveSheet>
  );
}
