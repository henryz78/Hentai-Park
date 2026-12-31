import { NumberField } from '../shared/number-field.js';
import { timelineStyle } from '../seek-preview.js';
import { openingFeed } from '../opening-feed.js';
// 按站点、分区与筛选条件加载列表，验证后的重试保留已读页及滚动位置。
import { useSearchSuggestions } from '../shared/search-suggestions.js';
import { SuggestionList } from '../shared/suggestion-list.js';
import { resetDependents } from '../shared/filter-dependencies.js';
import { useResultFilters } from '../result-filters.js';
import { useEffect, useLayoutEffect, useRef, useState, type FormEvent, type ReactNode } from 'react';
import { AdaptiveSheet, StatusMessage, confirmAction, showToast } from '@hentai-park/design-system';
import { useSourceFeed } from '../source-feed.js';
import { allPages, api, type ApiWork, type Source } from '../api.js';
import { navigateClick } from '../app/app-context.js';
import { clearSiteResponseTimes } from '../site-speed.js';
import { ContentShelf, NavigationIcon, categoryLabels, domainOrder } from '../browse-ui.js';
import { pluginText, t } from '../i18n.js';
import { MaintenanceStatus } from '../maintenance-status.js';
import { useBackDismissable } from '../native.js';
import { PageHeader, StateView, errorMessage, useAsync, useServerVersion } from '../page-ui.js';
import { usePreferences } from '../preferences.js';
import {
  // 展示本站的搜索辅助操作与用户授权的联想。
  SearchTools,
  // 判断是否允许自动请求含有输入词的动态筛选与联想。
  useSearchInputPrivacy,
} from '../search-tools.js';
import ShortVideoPage from '../short-video.js';
import {
  // 在支持作者目录的站点显示分栏和原站入口。
  AuthorProfile,
  // 独立提交作者查询，避免向作品联想发送昵称。
  AuthorSearch,
} from '../author-directory.js';
import {CollectAuthorQueue} from '../author-playlists.js';
import { canUninstall, SourceManagement, sourceMoves, SourceSelectionBar } from '../source-management.js';
// 仅为当前目录请求失败的分页提供原地验证与恢复。
import { ReadVerification } from '../source-login-controls.js';
import { categoryTitle, useSiteFilters } from '../site-filters.js';
import { SourcePackageControls } from '../source-packages-controls.js';
import { SourceAccountSheet, useSiteAccount } from '../shared/source-account-sheet.js';
import { DirectoryLabel, FilterCheckStatus, isChoice, SourceChoices, SourceDirectory, useOptionValidity } from '../source-directory.js';
import {
  activeFilterCount, directoryFields, filterPreset, parseFilters, useVerifiedFilters,
  type DirectoryFeed, type SourceFilterDeclaration,
} from '../shared/source-options.js';
import { defaultLayout, useBrowseView, useCardReturn } from '../shared/browse-view.js';
import { WorkCard, WorkGrid } from '../shared/work-card.js';

export { parsePastedCredentials } from '../shared/source-account-sheet.js';

export type ReviewSource = Source & {
  candidate?: {
    manifest: Record<string, unknown>;
    version: string;
    sha256: string;
    permissions: { added: string[]; removed: string[] };
  };
};

export function SourceStatus({ source, manifest }: { source: Source; manifest: Record<string, unknown> }) {
  if (!Object.keys(manifest).length) {
    return (
      <StatusMessage tone="danger" title={t('站点能力缺失')}>
        {t('服务端未返回 manifest，暂时无法安全渲染该站点。')}
      </StatusMessage>
    );
  }
  if (!source.enabled) {
    return (
      <StatusMessage tone="warning" title={t('站点已停用')}>
        {t('该站点已被停用，启用后才能浏览内容。')}
      </StatusMessage>
    );
  }
  const status = String(source.status ?? manifest.status ?? '');
  if (status === 'rate_limited' || status === 'limited') {
    return (
      <StatusMessage tone="warning" title={t('站点限流')}>
        {t('服务端正在限流，请稍后再试。')}
      </StatusMessage>
    );
  }
  if (status === 'login_required' || manifest.requiresLogin === true) {
    return (
      <StatusMessage tone="warning" title={t('需要登录')}>
        {t('请先完成站点登录。')}
      </StatusMessage>
    );
  }
  if (status === 'verification_required' || manifest.requiresVerification === true) {
    return (
      <StatusMessage tone="warning" title={t('需要验证')}>
        {t('请先完成站点验证。')}
      </StatusMessage>
    );
  }
  if (source.error) {
    return (
      <StatusMessage tone="danger" title={t('站点部分失败')}>
        {source.error}
      </StatusMessage>
    );
  }
  if (status === 'partial') {
    return (
      <StatusMessage tone="warning" title={t('部分内容不可用')}>
        {t('部分目录未能加载，其余内容仍可浏览。')}
      </StatusMessage>
    );
  }
  if (status === 'unavailable') {
    return (
      <StatusMessage tone="danger" title={t('站点不可用')}>
        {t('站点无法加载内容。')}
      </StatusMessage>
    );
  }
  return (
    <StatusMessage title={t('站点已启用')}>
      {t('manifest 已加载；实际网络可用性以目录请求结果为准。')}
    </StatusMessage>
  );
}

export function SourcePackageReview({
  item,
  batch = false,
  action,
  busy,
  onConfirm,
  onCancel,
}: {
  item: ReviewSource;
  batch?: boolean;
  action: 'install' | 'update';
  busy: boolean;
  onConfirm: () => void;
  onCancel: () => void;
}) {
  const candidate = item.candidate;
  if (!candidate) {
    return (
      <StatusMessage tone="danger" title={t('没有可信候选包')}>
        {t('服务端未提供可审阅的安装包，无法确认安装或更新。')}
      </StatusMessage>
    );
  }
  return (
    <section className="settings-panel" role="region" aria-label={t('插件权限审阅')}>
      <h2>{action === 'install' ? t('安装前审阅') : t('更新前审阅')}</h2>
      <p>
        {String(candidate.manifest.name ?? item.source)} · {item.source}
      </p>
      <p>
        {t('当前版本：')}
        {item.installed ? item.version ?? String(item.manifest?.version ?? '') : t('未安装')}
        {t(' → 目标版本：')}
        {candidate.version}
      </p>
      <p>
        {t('类型：')}
        {String(candidate.manifest.type ?? '')}
        {t(' · 分类：')}
        {String(candidate.manifest.category ?? '')}
        {t(' · 最低应用版本：')}
        {String(candidate.manifest.minAppVersion ?? '')}
      </p>
      <p>
        SHA-256：<code>{candidate.sha256}</code>
      </p>
      <h3>{t('新增权限')}</h3>
      {candidate.permissions.added.length ? (
        <ul>
          {candidate.permissions.added.map((value) => (
            <li key={value}>{value}</li>
          ))}
        </ul>
      ) : (
        <p>{t('无新增权限')}</p>
      )}
      <h3>{t('移除权限')}</h3>
      {candidate.permissions.removed.length ? (
        <ul>
          {candidate.permissions.removed.map((value) => (
            <li key={value}>{value}</li>
          ))}
        </ul>
      ) : (
        <p>{t('无移除权限')}</p>
      )}
      <p>
        {action === 'install'
          ? t('确认后执行插件代码，并允许访问上述声明的网络与能力。')
          : t('更新会替换当前插件；新增权限可能扩大可访问范围。校验或安装失败时保留上一可用版本，可在站点页回滚。')}
      </p>
      {!batch && <div className="action-row">
        <button className="primary-link" disabled={busy} onClick={onConfirm}>
          {action === 'install' ? t('确认安装') : t('确认更新')}
        </button>
        <button className="secondary-link" disabled={busy} onClick={onCancel}>
          {t('取消审阅')}
        </button>
      </div>}
    </section>
  );
}

export function withinWorkDates(work: ApiWork, from: string, to: string) {
  if (!from && !to) return true;
  const uploaded = work.uploaded ?? '';
  const date = /^\d{4}-\d{2}-\d{2}$/.test(uploaded) ? uploaded : (() => {
    const value = new Date(uploaded);
    if (!Number.isFinite(value.getTime())) return '';
    return [value.getFullYear(), String(value.getMonth()+1).padStart(2,'0'), String(value.getDate()).padStart(2,'0')].join('-');
  })();
  return Boolean(date && (!from || date >= from) && (!to || date <= to));
}

export function SourceSearchForm(props: SourceFormProps) {
  const params = new URLSearchParams(window.location.search);
  const prefs = usePreferences();
  const feed = params.get('feed') ?? openingFeed(props.manifest, prefs.settings.homePreferLatest);
  if (!prefs.ready) return null;
  return <SourceFilterFields key={JSON.stringify([props.source, feed, params.get('filters'), params.get('q'), params.get('from'), params.get('to')])}
    {...props} feedKey={feed} />;
}

type SourceFormProps = {
  source: string;
  manifest: Record<string, unknown>;
  navigate: (to: string) => void;
  browse?: boolean;
  results?: boolean;
  onApplied?: () => void;
  onReapply?: () => void;
  view?: 'grid' | 'list';
};

function SourceFilterFields({
  source,
  manifest,
  navigate,
  browse = false,
  results = false,
  onApplied, onReapply,
  feedKey, view,
}: SourceFormProps & { feedKey: string }) {
  const params = new URLSearchParams(window.location.search);
  const prefs = usePreferences();
  const scope = JSON.stringify([source, browse ? feedKey : null]);
  const presets = (prefs.settings.rememberedFilters ?? {}) as Record<string,string>;
  const feeds: DirectoryFeed[] = Array.isArray(manifest.feeds) ? manifest.feeds : [];
  const selectedFeed = feeds.find(item => item.key === feedKey);
  const directory = browse ? directoryFields(selectedFeed) : undefined;
  const declarations = browse
    ? selectedFeed?.options ?? []
    : Array.isArray(manifest.searchFilters)
      ? (manifest.searchFilters as SourceFilterDeclaration[])
      : [];
  const routeApplies = browse || params.get('source') === source;
  const routeFilters = routeApplies ? params.get('filters') : null;
  const savedParams = filterPreset(new URLSearchParams(presets[scope]), declarations, directory?.keys);
  const initial = routeApplies && (routeFilters !== null || params.has('from') || params.has('to')) ? params : savedParams;
  const [from, setFrom] = useState(initial.get('from') ?? '');
  const [to, setTo] = useState(initial.get('to') ?? '');
  const [remember, setRemember] = useState(Boolean(presets[scope]));
  const [query, setQuery] = useState(!browse && routeApplies ? params.get('q') ?? '' : '');
  const [filterKeyword, setFilterKeyword] = useState(query);
  const { allowSuggestions, recordInput } = useSearchInputPrivacy();
  const [filters, setFilters] = useState<Record<string, unknown>>(() => {
    try {
      const value = JSON.parse(initial.get('filters') ?? '{}');
      if (!value || typeof value !== 'object' || Array.isArray(value)) return {};
      const next = { ...value };
      delete next.common;
      for (const item of declarations) {
        const saved = next[item.key];
        if (item.type === 'multi' && (typeof saved === 'string' || typeof saved === 'number')) next[item.key] = [saved];
      }
      return next;
    } catch {
      return {};
    }
  });
  const [startFilters] = useState(filters);
  const initialServerFilters = filters === startFilters && from === (initial.get('from') ?? '') && to === (initial.get('to') ?? '');
  const common = browse
    ? selectedFeed?.commonFilters ?? {}
    : manifest.searchCommonFilters && typeof manifest.searchCommonFilters === 'object'
      ? (manifest.searchCommonFilters as Record<string, { range?: true | string[]; sort?: true | string[] }>)
      : {};
  const initialCommon = (() => {
    try {
      return JSON.parse(initial.get('filters') ?? '{}').common ?? {};
    } catch {
      return {};
    }
  })() as Record<string, { order?: string; min?: number; max?: number }>;
  const initialDimension = Object.keys(initialCommon)[0] ?? '';
  const [sort, setSort] = useState(initialCommon[initialDimension]?.order ?? '');
  const [minimum, setMinimum] = useState(
    initialCommon[initialDimension]?.min === undefined ? '' : String(initialCommon[initialDimension]!.min),
  );
  const [maximum, setMaximum] = useState(
    initialCommon[initialDimension]?.max === undefined ? '' : String(initialCommon[initialDimension]!.max),
  );
  const [dimension, setDimension] = useState(initialDimension);
  const effectiveValues = Object.fromEntries(declarations.map((item) => [item.key, filters[item.key] ?? item.default]));
  // 混合站点的纯文本栏目和搜索选项可以单独关闭相册，不影响其他作品。
  const albumAvailable = (!browse || selectedFeed?.albumAvailable !== false) &&
    !declarations.some(item => item.values?.some(option =>
      option.value === effectiveValues[item.key] && option.albumAvailable === false));
  const updateValue = (key: string, value: unknown) =>
    setFilters((current) => {
      const next = { ...current };
      if (value === undefined) delete next[key];
      else next[key] = value;
      return resetDependents(next, declarations, key);
    });
  const [composing, setComposing] = useState(false);
  const [suggestedKeyword, setSuggestedKeyword] = useState('');
  const eligibleKeyword = !composing && allowSuggestions && query.trim() && !/\s$/.test(query) ? query : '';
  useEffect(() => {
    if (!eligibleKeyword) {
      setSuggestedKeyword('');
      return;
    }
    const timer = setTimeout(() => setSuggestedKeyword(eligibleKeyword), 300);
    return () => clearTimeout(timer);
  }, [eligibleKeyword]);
  const editKeyword = (value: string) => {
    recordInput();
    if (value === query) return;
    setQuery(value);
    setFilters(current => resetDependents({...current}, declarations));
  };
  // Share the same keyword permission gate between the request and its dependents.
  const allowedKeyword = !browse && !composing && (query === filterKeyword || eligibleKeyword && query === suggestedKeyword)
    ? query : undefined;
  const { invalid, validation } = useOptionValidity(
    declarations.filter(item => isChoice(item) && !directory?.keys.has(item.key)), effectiveValues, allowedKeyword,
  );
  const [keywordFocused, setKeywordFocused] = useState(false);
  const resolving = useRef<AbortController | null>(null);
  useEffect(() => () => resolving.current?.abort(), [source, query]);
  const caps = (manifest.capabilities ?? {}) as Record<string, unknown>;
  const { suggestions } = useSearchSuggestions({
    term: keywordFocused && caps.searchSuggestions === true ? eligibleKeyword : '',
    source, excluded: '', resolve: false,
  });
  if (browse ? !feeds.length || caps.feed !== true : caps.search !== true && caps.metadataSearch !== true) return null;
  const dimensions: Record<string, string> = {
    pages: t('页数'),
    likes: t('点赞数'),
    duration: t('时长'),
    score: t('评分'),
    favorites: t('收藏数'),
  };
  const selected = common[dimension];
  const ranges = selected?.range === true ? ['min', 'max'] : selected?.range ?? [];
  const orders = selected?.sort === true ? ['asc', 'desc'] : selected?.sort ?? [];
  const prefix = browse ? t('目录筛选：') : t('搜索筛选：');

  const canSubmit = !invalid && (browse ? !!feedKey : !!query.trim() || Object.keys(filters).length > 0);
  const submit = (term: string, keywords?: string[], album = false) => {
    if (composing || !canSubmit) return;
    const values = term === query ? {...filters} : resetDependents({...filters}, declarations);
    for (const item of declarations) {
      if (!directory?.keys.has(item.key) && item.type === 'multi' && Array.isArray(values[item.key]) && !(values[item.key] as unknown[]).length) delete values[item.key];
      if (!directory?.keys.has(item.key) && !item.dynamic && values[item.key] === undefined && item.default !== undefined
        && item.default !== '') values[item.key] = item.default;
    }
    if (dimension && (sort || minimum || maximum)) {
      values.common = {
        [dimension]: {
          ...(sort ? { order: sort } : {}),
          ...(minimum ? { min: Number(minimum) } : {}),
          ...(maximum ? { max: Number(maximum) } : {}),
        },
      };
    }
    const applied = new URLSearchParams();
    if (Object.keys(values).length) applied.set('filters', JSON.stringify(values));
    if (from) applied.set('from', from);
    if (to) applied.set('to', to);
    const next = {...presets};
    const saved = remember && filterPreset(applied, declarations, directory?.keys).toString();
    if (saved) next[scope] = saved;
    else delete next[scope];
    if (next[scope] !== presets[scope]) void prefs.save({rememberedFilters: next});
    onApplied?.();
    if (album) {
      navigate(
        '/album/' +
          encodeURIComponent(source) +
          '?scope=' +
          encodeURIComponent(
            JSON.stringify(
              browse
                ? {
                    feed: feedKey,
                    options: Object.fromEntries(Object.entries(values).filter(([key]) => key !== 'common')),
                    ...(values.common ? { common: values.common } : {}),
                  }
                : {
                    search: {
                      keyword: term.trim(),
                      filters: Object.fromEntries(Object.entries(values).filter(([key]) => key !== 'common')),
                      ...(values.common ? { common: values.common } : {}),
                    },
                  },
            ),
          ),
      );
      return;
    }
    if (initialServerFilters && (browse || results) && dimension === initialDimension
      && sort === (initialCommon[dimension]?.order ?? '') && minimum === String(initialCommon[dimension]?.min ?? '')
      && maximum === String(initialCommon[dimension]?.max ?? '') && remember === Boolean(presets[scope])) {
      onReapply?.();
      return;
    }
    if (results) {
      const destination = new URLSearchParams(params);
      for (const key of ['cursor', 'filters', 'from', 'to']) destination.delete(key);
      applied.forEach((value,key) => destination.set(key,value));
      if (!applied.has('filters')) destination.set('filters','');
      if ((applied.get('filters') ?? '') !== (initial.get('filters') ?? '')
        || from !== (initial.get('from') ?? '') || to !== (initial.get('to') ?? '')) navigate('/search?' + destination.toString());
      return;
    }
    if (browse) {
      const destination = new URLSearchParams(params);
      for (const key of ['cursor', 'filters', 'from', 'to', 'directory']) destination.delete(key);
      destination.set('feed', feedKey);
      if (view) destination.set('view', view);
      destination.set('filters', '');
      applied.forEach((value, key) => destination.set(key, value));
      navigate('/source/' + encodeURIComponent(source) + '?' + destination);
    } else {
      navigate('/search?' + new URLSearchParams({
        q: term.trim(), scope: caps.search === true ? 'all' : 'metadata', source, ...(view ? {view} : {}),
        ...Object.fromEntries(applied),
        ...(keywords ? { keywords: JSON.stringify(keywords) } : {}),
      }));
    }
  };

  // 显式提交的站内单作品链接可直达，普通关键词、相册和筛选提交仍使用原搜索流程。
  const submitForm = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (composing || !canSubmit) return;
    resolving.current?.abort();
    const album = (event.nativeEvent as SubmitEvent).submitter?.getAttribute('value') === 'album';
    const input = query.trim();
    if (!browse && !results && !album && caps.resolveContentLink && /^https:\/\/\S+$/.test(input)) {
      const controller = new AbortController();
      resolving.current = controller;
      try {
        const { items } = await api.resolveSearch(input, source, controller.signal);
        if (controller.signal.aborted) return;
        const target = items.length === 1 ? items[0] : undefined;
        if (target?.type === 'search' && caps.searchAuthors && target.href?.startsWith('/source/')) {
          navigate(target.href);
          return;
        }
        if (target?.type === 'work' && target.href?.startsWith('/work/')) {
          navigate(target.href);
          return;
        }
      } catch (error) {
        if (!controller.signal.aborted) showToast(errorMessage(error), 'warning');
        return;
      }
    }
    submit(query, undefined, album);
  };

  return (
    <form className="source-search-form"
      aria-label={browse ? t('目录筛选与排序') : t('站内搜索与筛选')}
      onSubmit={submitForm}
    >
      {browse || results ? null : (
        <div className="site-keyword"
          onBlur={event => {
            if (!event.currentTarget.contains(event.relatedTarget)) setKeywordFocused(false);
          }}
          onKeyDown={event => {
            if (!composing && event.key === 'Escape' && suggestions.length) {
              event.preventDefault();
              setKeywordFocused(false);
            }
          }}>
          <label>
            {t('站内关键词')}
            <input aria-label={t('站内关键词')} required={!Object.keys(filters).length} value={query}
              onFocus={() => setKeywordFocused(true)}
              onCompositionStart={() => setComposing(true)}
              onCompositionEnd={() => setComposing(false)}
              onChange={event => { setKeywordFocused(true); editKeyword(event.target.value); }} />
          </label>
          {suggestions.length > 0 && (
            <div className="search-combobox-dropdown" role="group" aria-label={t('搜索建议')}>
              <SuggestionList items={suggestions} choose={keyword => submit(keyword)} />
            </div>
          )}
        </div>
      )}
      {!browse && !results && !allowSuggestions && query.trim() && query !== filterKeyword &&
        declarations.some((item) => item.dynamic && item.keywordDependent) ? (
        <button className="chip" type="button" onClick={() => setFilterKeyword(query)}>
          {t('用当前关键词加载筛选选项')}
        </button>
      ) : null}
      {declarations.map((item) => {
        if (directory?.keys.has(item.key)) return null;
        const value = effectiveValues[item.key];
        if (isChoice(item)) {
          return (
            <SourceChoices
              manifest={manifest}
              {...validation(item)}
              implicit={!Object.hasOwn(filters, item.key)}
              key={item.key}
              source={source}
              scope={browse ? 'feed' : 'search'}
              feed={browse ? feedKey : undefined}
              item={item}
              values={effectiveValues}
              keyword={item.keywordDependent ? allowedKeyword : undefined}
              value={value}
              onChange={(next) => updateValue(item.key, next)}
            />
          );
        }
        if (item.type === 'number' && typeof item.min === 'number' && typeof item.max === 'number' && item.max > item.min) {
          const step = item.step ?? 1;
          const digits = String(step).split('.')[1]?.length ?? 0;
          const current = Math.max(item.min, Math.min(item.max, Number(value ?? item.min)));
          const label = prefix + pluginText(manifest, item.label);
          const reset = Number(item.default ?? item.min);
          return <div key={item.key} className="source-value" role="group" aria-label={label}>
            <span>{pluginText(manifest, item.label)}</span>
            <NumberField label={label} min={item.min} max={item.max} step={step} value={Number(current.toFixed(digits))}
              onCommit={next => updateValue(item.key, next)} />
            <button type="button" className="plain-tool" disabled={current === reset}
              onClick={() => updateValue(item.key, reset)}>{t('重置')}</button>
            <input type="range" aria-label={label} min={item.min} max={item.max} step={step} value={current}
              style={timelineStyle(current - item.min, item.max - item.min)}
              onChange={event => updateValue(item.key, event.currentTarget.valueAsNumber)} />
          </div>;
        }
        return (
          <label key={item.key}>
            {pluginText(manifest, item.label)}
            {item.type === 'switch' ? (
              <input
                type="checkbox"
                role="switch"
                aria-label={prefix + item.label}
                checked={value === true}
                onChange={(event) => updateValue(item.key, event.target.checked)}
              />
            ) : (
              <input
                aria-label={prefix + item.label}
                min={item.min} max={item.max}
                type={item.type === 'number' ? 'number' : item.type === 'password' ? 'password' : 'text'}
                value={typeof value === 'string' || typeof value === 'number' ? value : ''}
                onChange={(event) =>
                  updateValue(
                    item.key,
                    event.target.value ? (item.type === 'number' ? Number(event.target.value) : event.target.value) : undefined,
                  )
                }
              />
            )}
          </label>
        );
      })}
      {Object.keys(common).length ? (
        <>
          <label>
            {t('筛选维度')}
            <select
              aria-label={prefix + t('维度')}
              value={dimension}
              onChange={(event) => {
                setDimension(event.target.value);
                setSort('');
                setMinimum('');
                setMaximum('');
              }}
            >
              <option value="">{t('来源默认')}</option>
              {Object.keys(common).map((key) => (
                <option key={key} value={key}>
                  {dimensions[key] ?? key}
                </option>
              ))}
            </select>
          </label>
          {orders.length ? (
            <label>
              {t('排序方向')}
              <select aria-label={prefix + t('排序方向')} value={sort} onChange={(event) => setSort(event.target.value)}>
                <option value="">{t('来源默认')}</option>
                {orders.map((order) => (
                  <option key={order} value={order}>
                    {order === 'asc' ? t('升序') : t('降序')}
                  </option>
                ))}
              </select>
            </label>
          ) : null}
          {ranges.includes('min') ? (
            <label>
              {t('最小值')}
              <input
                aria-label={prefix + t('最小值')}
                type="number"
                min={dimension === 'score' ? undefined : 0}
                step={dimension === 'duration' ? 'any' : 1}
                value={minimum}
                onChange={(event) => setMinimum(event.target.value)}
              />
            </label>
          ) : null}
          {ranges.includes('max') ? (
            <label>
              {t('最大值')}
              <input
                aria-label={prefix + t('最大值')}
                type="number"
                min={minimum || (dimension === 'score' ? undefined : 0)}
                step={dimension === 'duration' ? 'any' : 1}
                value={maximum}
                onChange={(event) => setMaximum(event.target.value)}
              />
            </label>
          ) : null}
        </>
      ) : null}
      <label>{t('起始日期')}<input type="date" value={from} max={to || undefined} onChange={e => setFrom(e.target.value)} /></label>
      <label>{t('结束日期')}<input type="date" value={to} min={from || undefined} onChange={e => setTo(e.target.value)} /></label>
      <div className="action-row" style={{ flexBasis: '100%', margin: 0 }}>
        <label className="remember-filters"><input type="checkbox" checked={remember} onChange={e => setRemember(e.target.checked)} />{t('记住筛选项')}</label>
        <button className="primary-link" disabled={!canSubmit}>
          {results ? t('应用筛选') : browse ? t('应用目录条件') : t('搜索此站')}
        </button>
        {browse || results ? (
          <button
            type="button"
            className="chip"
            onClick={() => {
              setFrom(''); setTo('');
              setFilters(current => Object.fromEntries(Object.entries(current).filter(([key]) => directory?.keys.has(key))));
              setDimension('');
              setSort('');
              setMinimum('');
              setMaximum('');
            }}
          >
            {t('重置筛选')}
          </button>
        ) : null}
        {caps.album === true && albumAvailable ? (
          <button className="chip" value="album" disabled={!canSubmit}>
            {t('浏览相册')}
          </button>
        ) : null}
      </div>
      {!browse && !results ? (
        <SearchTools keyword={composing ? '' : query} source={source} navigate={navigate} search={submit} />
      ) : null}
    </form>
  );
}

export function SourcesPage({ navigate }: { navigate: (to: string) => void }) {
  const version = useServerVersion();
  const state = useAsync(() => allPages(api.sources), [], undefined, { cacheKey: 'source-catalog', refreshKey: version });
  const [source, setSource] = useState('');
  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const [review, setReview] = useState<ReviewSource>();

  const installPanel = useRef<HTMLDetailsElement>(null);
  const [updates, setUpdates] = useState<ReviewSource[]>([]);
  const pending = (state.data as ReviewSource[] | undefined)?.filter(item =>
    item.bundledUpdate && item.candidate && item.installedSha256 && item.version) ?? [];
  const [selecting, setSelecting] = useState(false);
  const [chosen, setChosen] = useState<string[]>([]);
  const installed = state.data?.filter(item => item.installed !== false) ?? [];
  const prefs = usePreferences();
  const grouping = prefs.settings.homeSourceDomains as Record<string, string> | undefined;
  const categoryOf = (item: {source: string; manifest?: Record<string, unknown>}) => {
    const id = grouping?.[item.source];
    return id && domainOrder.includes(id) ? id : String(item.manifest?.category || 'other');
  };
  const filters = useSiteFilters(state.data ?? [], categoryOf, item =>
    [item.source, item.manifest?.name, item.manifest?.description], busy, () => setChosen([]));
  const visibleInstalled = filters.visible.filter(item => item.installed !== false);
  const selected = visibleInstalled.filter(item => chosen.includes(item.source));
  const moves = sourceMoves(installed, selected, prefs.settings.homeSourceOrder);
  // A preferences refresh while the panel is open must not silently approve a new order.
  const reviewed = useRef<{ moves: typeof moves; grouping: typeof grouping; selected: Source[] } | null>(null);
  const reviewBatch = () => {
    reviewed.current = { moves, grouping, selected };
    setMessage('');
  };
  const startSelection = useRef<HTMLButtonElement>(null);
  const lastRow = useRef<HTMLLIElement | null>(null);
  const returnFocus = useRef(false);
  const current = useRef<Source[]>([]);
  useLayoutEffect(() => {
    current.current = state.error ? [] : visibleInstalled;
    if (selecting && state.data && chosen.length !== selected.length) {
      setChosen(selected.map(item => item.source));
    }
    if (!selecting && returnFocus.current) {
      returnFocus.current = false;
      const row = lastRow.current?.isConnected ? lastRow.current : null;
      const target = row?.querySelector('a') ?? startSelection.current;
      target?.focus({ preventScroll: true });
      (row ?? target)?.scrollIntoView({ block: 'nearest' });
    }
    return () => { current.current = []; };
  });
  const cancelSelection = () => {
    returnFocus.current = true;
    setSelecting(false);
    setChosen([]);
  };
  const unchanged = (items: Source[]) => items.every(before => current.current.some(now =>
    before.source === now.source && before.enabled === now.enabled && before.custom === now.custom &&
    before.version === now.version && before.installedSha256 === now.installedSha256));
  const notify = (value: string, failed = false) => {
    setMessage(value);
    showToast(value, failed ? 'warning' : 'success');
  };
  const organize = async (action: 'first' | 'last' | 'category', domain = '') => {
    const preview = reviewed.current;
    if (!preview || !selected.length || busy || (action !== 'category' && !moves[action])) return;
    if (selected.length !== preview.selected.length || preview.selected.some(item => !chosen.includes(item.source))
      || !unchanged(preview.selected)) {
      reviewBatch();
      return notify(t('选择已变化，请重新确认。'), true);
    }
    setBusy(true);
    try {
      const {settings, version} = await api.settings();
      if (preview !== reviewed.current || !unchanged(selected)) return notify(t('选择已变化，请重新确认。'), true);
      const latest = sourceMoves(installed, selected, settings.homeSourceOrder);
      const conflict = (text: string) => {
        reviewed.current = { moves: latest, grouping: settings.homeSourceDomains as typeof grouping, selected };
        window.dispatchEvent(new Event('hp:invalidate'));
        notify(text, true);
      };
      if (action === 'category') {
        const domains = new Map(Object.entries(settings.homeSourceDomains ?? {}));
        if (selected.some(item => domains.get(item.source) !== preview.grouping?.[item.source])) {
          return conflict(t('选择已变化，请重新确认。'));
        }
        for (const item of selected) {
          if (domain) domains.set(item.source,domain);
          else domains.delete(item.source);
        }
        await api.updateSettings({homeSourceDomains: Object.fromEntries(domains)}, version);
      } else {
        const next = latest[action];
        if (!next || JSON.stringify(next) !== JSON.stringify(preview.moves[action])) {
          return conflict(t('首页偏好已在其他页面变更，请确认后重新保存。'));
        }
        await api.updateSettings({homeSourceOrder: next}, version);
        clearSiteResponseTimes();
      }
      notify(t('操作已完成'));
      cancelSelection();
      window.dispatchEvent(new Event('hp:invalidate'));
    } catch (error) {
      notify(errorMessage(error), true);
    } finally { setBusy(false); }
  };

  const changeSelected = async (enabled: boolean | 'uninstall', single?: Source) => {
    const removing = enabled === 'uninstall';
    const scope = single ? [single] : selected;
    const targets = removing ? scope.filter(canUninstall) : scope.filter(item => Boolean(item.enabled) !== enabled);
    if (!targets.length || busy) return;
    const label = removing ? t('卸载') : enabled ? t('启用站点') : t('停用站点');
    const names = targets.map(item => String(item.manifest?.name ?? item.source) + ' (' + item.source + ')').join('\n');
    const title = removing ? t(single ? '卸载插件' : '卸载所选第三方站点？') : label;
    if (!await confirmAction({
      title: single ? title : title + ' · ' + targets.length,
      confirmLabel: label,
      danger: removing,
      description: removing ? t('卸载后已收藏和历史记录保留，插件脚本将被移除。') + '\n' + names : names,
    })) return;
    if (!unchanged(targets)) return notify(t('选择已变化，请重新确认。'), true);
    setBusy(true);
    try {
      const failures: string[] = [];
      const retry: string[] = [];
      for (const item of targets) {
        try {
          const result = removing
            ? await api.uninstallSource(item.source, item.installedSha256)
            : await api.sourceAction(item.source, 'enable', { enabled });
          if (result.status !== (removing ? 'uninstalled' : 'completed')) throw new Error(t('服务端未确认操作完成'));
        } catch (error) {
          failures.push(item.source + ' · ' + errorMessage(error));
          retry.push(item.source);
        }
      }
      if (!single) {
        if (retry.length) setChosen(retry);
        else cancelSelection();
      }
      const summary = label + ' ' + (targets.length - retry.length) + ' / ' + targets.length;
      setMessage([summary, ...failures].join(' · '));
      showToast(summary, failures.length ? 'warning' : 'success');
      window.dispatchEvent(new Event('hp:invalidate'));
    } finally {
      setBusy(false);
    }
  };

  const prepare = async (event: FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setMessage('');
    setReview(undefined);
    try {
      const value = (await api.source(source.trim())) as ReviewSource;
      if (!value.candidate) throw new Error(t('服务端未提供可信候选包'));
      setReview(value);
    } catch (error) {
      setMessage(errorMessage(error));
    } finally {
      setBusy(false);
    }
  };

  const applyUpdates = async () => {
    if (busy || !updates.length) return;
    setBusy(true);
    const failures: string[] = [];
    try {
      for (const item of updates) {
        try {
          const result = await api.sourceAction(item.source, 'update', {
            action: 'update', expectedVersion: item.candidate!.version, expectedSha256: item.candidate!.sha256,
            expectedCurrentVersion: item.version, expectedCurrentSha256: item.installedSha256,
          });
          if (result.status !== 'completed') throw new Error(t('服务端未确认操作完成'));
        } catch (error) {
          failures.push(item.source + ' · ' + errorMessage(error));
        }
      }
      const summary = t('更新') + ' ' + (updates.length - failures.length) + ' / ' + updates.length;
      notify([summary, ...failures].join(' · '), !!failures.length);
      setUpdates([]);
      window.dispatchEvent(new Event('hp:invalidate'));
    } finally {
      setBusy(false);
    }
  };

  const install = async () => {
    if (!review) return;
    setBusy(true);
    setMessage(t('正在安装…'));
    try {
      const latest = (await api.source(review.source)) as ReviewSource;
      if (JSON.stringify([latest.version, latest.candidate]) !== JSON.stringify([review.version, review.candidate])) {
        setReview(latest);
        throw new Error(t('候选包或当前版本已变化，请重新审阅后确认'));
      }
      const value = await api.sourceAction(review.source, 'update', {
        action: 'install',
        expectedSha256: review.candidate?.sha256,
        expectedVersion: review.candidate?.version,
        expectedCurrentVersion: review.version ?? null,
        expectedCurrentSha256: review.installedSha256,
      });
      if (value.status !== 'completed') throw new Error(t('服务端未确认安装完成'));
      setMessage(t('服务端安装状态：') + String(value.status));
      setReview(undefined);
    } catch (error) {
      setMessage(errorMessage(error));
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <PageHeader title={t('站点')} description={t('安装包、权限与版本由服务端索引校验。')}>
        {!selecting && installed.length > 0 && <button type="button" className="chip" onClick={() => {
          const panel = installPanel.current;
          if (!panel) return;
          panel.open = true;
          panel.querySelector('summary')?.focus({ preventScroll: true });
          panel.scrollIntoView({ block: 'start' });
        }}>{t('安装站点')}</button>}
      </PageHeader>
      <MaintenanceStatus />
      {review ? (
        <SourcePackageReview
          item={review}
          action="install"
          busy={busy}
          onConfirm={() => void install()}
          onCancel={() => {
            setReview(undefined);
            setMessage(t('已取消安装，未提交安装请求'));
          }}
        />
      ) : null}
      {message ? <p role="status">{message}</p> : null}
      <StateView loading={state.loading} error={state.error} empty={!state.loading && !state.error && !state.data?.length}>
        {filters.controls}
        {selecting ? (
          <SourceSelectionBar visible={visibleInstalled} selected={selected} grouping={grouping} busy={busy}
            onReview={reviewBatch} message={message}
            moves={moves} cancel={cancelSelection} choose={setChosen} change={changeSelected} organize={organize} />
        ) : installed.length > 0 && (
          <div className="action-row">
            <button ref={startSelection} type="button" className="chip" disabled={busy || !visibleInstalled.length}
              onClick={() => { lastRow.current = null; setSelecting(true); }}>{t('批量操作')}</button>
            {pending.length > 0 && !updates.length && (
              <button type="button" className="chip" disabled={busy}
                onClick={() => { setReview(undefined); setMessage(''); setUpdates(pending); }}>
                {t('更新前审阅')} · {pending.length}
              </button>
            )}
          </div>
        )}
        {updates.length > 0 && <>
          {updates.map(item => (
            <div key={item.source}>
              <SourcePackageReview item={item} action="update" batch busy={busy}
                onCancel={() => setUpdates([])} onConfirm={() => void applyUpdates()} />
              <button type="button" className="chip" disabled={busy}
                onClick={() => setUpdates(list => list.filter(row => row.source !== item.source))}>
                {t('取消审阅')} · {String(item.manifest?.name ?? item.source)}
              </button>
            </div>
          ))}
          <div className="action-row">
            <button className="primary-link" type="button" disabled={busy} onClick={() => void applyUpdates()}>
              {t('确认更新')} · {updates.length}
            </button>
            <button className="secondary-link" type="button" disabled={busy} onClick={() => setUpdates([])}>
              {t('取消审阅')}
            </button>
          </div>
        </>}
        <ul className="chapter-list source-manager-list">
          {filters.visible.map((item) => {
            const href = '/source/' + encodeURIComponent(item.source);
            const name = String(item.manifest?.name ?? item.source);
            const removable = canUninstall(item);
            return (
              <li key={item.source}>
                {selecting && item.installed !== false ? (
                  <label className="remember-filters">
                    <input type="checkbox" disabled={busy} checked={chosen.includes(item.source)}
                      onChange={event => {
                        lastRow.current = event.currentTarget.closest('li');
                        setChosen(event.target.checked ? [...chosen, item.source] : chosen.filter(id => id !== item.source));
                      }} />
                    {name}
                  </label>
                ) : <a href={href} onClick={(event) => navigateClick(event, navigate, href)}>{name}</a>}
                <div className="site-row-actions">
                  <span className="chapter-state">
                    {item.installed === false ? t('未安装') : item.enabled ? t('已启用') : t('已停用')} ·{' '}
                    {categoryTitle(categoryOf(item))} · {String(item.manifest?.version ?? '')}
                  </span>
                  {!selecting && item.installed !== false ? (
                    <button
                      type="button"
                      className={removable ? 'chip danger-action' : 'chip'}
                      aria-label={t(removable ? '卸载' : item.enabled ? '停用站点' : '启用站点') + ' · ' + name}
                      disabled={busy}
                      onClick={event => {
                        event.currentTarget.focus({ preventScroll: true });
                        void changeSelected(removable ? 'uninstall' : !item.enabled, item);
                      }}
                    >
                      {t(removable ? '卸载' : item.enabled ? '停用站点' : '启用站点')}
                    </button>
                  ) : null}
                </div>
              </li>
            );
          })}
        </ul>
      </StateView>
      <details ref={installPanel} className="browse-tools" open={!state.loading && installed.length === 0}>
        <summary>{t('安装站点')}</summary>
        <SourcePackageControls installed={state.data ? installed : undefined} onInstalled={() => window.dispatchEvent(new Event('hp:invalidate'))} />
      </details>
      <details className="browse-tools">
        <summary>{t('安装站点标识')}</summary>
        <form className="form-row" onSubmit={(e) => void prepare(e)}>
          <input
            aria-label={t('安装站点标识')}
            disabled={busy}
            value={source}
            onChange={(event) => {
              setSource(event.target.value);
              setReview(undefined);
            }}
            required
            placeholder={t('官方索引中的站点标识')}
          />
          <button className="primary-link" disabled={busy || !source.trim()}>
            {t('安装站点')}
          </button>
        </form>
      </details>
    </>
  );
}

export function SourcePage({
  source,
  navigate,
  renderEmbeddedReader,
}: {
  source: string;
  navigate: (to: string) => void;
  renderEmbeddedReader: (parts: string[], active: boolean) => ReactNode;
}) {
  const prefs = usePreferences();
  const [loadRequested, setLoadRequested] = useState(false);
  const suppressFeed = !prefs.ready || (prefs.settings.dataSavingMode === 'super' && !loadRequested);
  useEffect(() => setLoadRequested(false), [source]);

  const [version, refreshSource] = useState(0);
  useEffect(() => {
    const invalidate = (event: Event) => {
      const target = (event as CustomEvent<{ source?: string }>).detail?.source;
      if (!target || target === source) refreshSource(value => value + 1);
    };
    window.addEventListener('hp:browse-invalidated', invalidate);
    return () => window.removeEventListener('hp:browse-invalidated', invalidate);
  }, [source]);
  const browseParams = new URLSearchParams(window.location.search);
  const browseLink = browseParams.get('link') ?? undefined;
  const browseCursor = browseParams.get('cursor') ?? undefined;
  const browseFeed = browseParams.get('feed') ?? undefined;
  const state = useAsync(() => api.source(source), [source], undefined, { cacheKey: 'source:' + source, refreshKey: version });
  const presets = (prefs.settings.rememberedFilters ?? {}) as Record<string,string>;
  const { current: savedView, change: changeView } = useBrowseView();
  const layoutOverride = savedView === 'list' || savedView === 'grid' ? savedView : undefined;
  const [filterDrawerOpen, setFilterDrawerOpen] = useState(false);
  const [searchOpened, setSearchOpened] = useState(false);
  const [authorMode, setAuthorMode] = useState(false);
  useEffect(() => { if (!searchOpened) setAuthorMode(false); }, [searchOpened]);
  useBackDismissable(searchOpened, () => setSearchOpened(false));
  const [managementOpened, setManagementOpened] = useState('');
  useBackDismissable(filterDrawerOpen, () => setFilterDrawerOpen(false));

  const isShortVideoList = state.data?.manifest?.category === 'shortvideo' && layoutOverride === 'list';
  const sourceInfo = state.data;
  const feedManifest = sourceInfo?.manifest ?? {};
  const feeds: DirectoryFeed[] = Array.isArray(feedManifest.feeds) ? feedManifest.feeds : [];
  const feedCapabilities = feedManifest.capabilities as Record<string, unknown> | undefined;
  const authorView = Boolean(browseLink && feedCapabilities?.searchAuthors === true);
  const activeFeed = browseFeed ?? openingFeed(feedManifest, prefs.settings.homePreferLatest);
  const selectedFeed = feeds.find(item => item.key === activeFeed);
  const directory = !browseLink && sourceInfo?.enabled && sourceInfo.installed !== false ? directoryFields(selectedFeed) : undefined;
  const scope = JSON.stringify([source, activeFeed]);
  const declarations = selectedFeed?.options ?? [];
  const applied = browseLink || ['filters', 'from', 'to'].some(key => browseParams.has(key))
    ? browseParams : filterPreset(new URLSearchParams(presets[scope]), declarations, directory?.keys);
  const browseFilters = applied.get('filters') ?? undefined;
  const activeValues = parseFilters(browseFilters);
  const directoryOpen = Boolean(directory && (browseParams.get('directory') === '1'
    || (selectedFeed?.directory?.mode === 'page' && !Object.hasOwn(parseFilters(browseParams.get('filters') ?? ''), directory.item.key))));
  const canLoadFeed = !directoryOpen && !suppressFeed && sourceInfo?.enabled === true && sourceInfo.installed !== false &&
    feedCapabilities?.feed === true;

  const from = applied.get('from') ?? '';
  const to = applied.get('to') ?? '';
  const check = useVerifiedFilters({
    enabled: canLoadFeed && !browseLink, source, feed: activeFeed, version: [version, feedManifest.version],
    values: activeValues, options: declarations,
  });
  // 作者首页由插件按实际投稿选栏。读取成功后再加载作品，防止先请求推荐列表。
  const authorLink = authorView && canLoadFeed ? browseLink : undefined;
  const profile = useAsync(async signal => authorLink ? api.searchAuthors(source, {url: authorLink}, signal) : null,
    [source, authorLink, version]);
  // Switching to the player keeps all previously fetched pages. The URL still identifies
  // the current page so opening the clip in a new tab can start at its own cursor.
  const clipScope = JSON.stringify([source, browseLink, browseFeed, browseFilters, from, to]);
  const start = useRef({scope: clipScope, cursor: browseCursor});
  const playingClips = feedManifest.category === 'shortvideo' && !isShortVideoList;
  if (!playingClips || start.current.scope !== clipScope) start.current = {scope: clipScope, cursor: browseCursor};
  const feed = useSourceFeed(
    // 未指定频道时由服务端用默认频道，只有“优先最新”需要写明；作者主页由插件选栏。
    { source, link: authorView ? profile.data?.selected : browseLink, feed: browseFeed ?? (!authorView && prefs.settings.homePreferLatest === true ? activeFeed || undefined : undefined),
      filters: browseFilters, cursor: start.current.cursor, limit: 24 },
    canLoadFeed && check.ready && (!authorView || Boolean(profile.data?.selected)), prefs.settings.dataSavingMode !== 'super', prefs.settings.incognito === true, version,
    JSON.stringify([from, to]), work => withinWorkDates(work, from, to),
  );
  const { cursor, sentinelRef, moreError, loadingMore, loadMore } = feed;

  useCardReturn(Boolean(feed.data) && !playingClips);

  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const [accountSite, setAccountSite] = useState<string>();
  const [accountVersion, refreshAccount] = useState(0);
  const [managedVersion, refreshManaged] = useState(0);
  const closeAccount = () => setAccountSite(undefined);
  const openAccount = () => {
    setAccountSite(source);
    refreshAccount(v => v + 1);
  };
  useEffect(() => {
    closeAccount();
    const events = ['hp:app-locked', 'hp:session-rotated', 'hp:unauthorized', 'hp:before-navigate', 'pagehide'];
    for (const name of events) window.addEventListener(name, closeAccount);
    return () => { for (const name of events) window.removeEventListener(name, closeAccount); };
  }, [source]);
  const [review, setReview] = useState<ReviewSource>();

  const sourceSnapshot = useRef<Source | undefined>(undefined);
  if (state.data) sourceSnapshot.current = state.data;
  const details = state.data ?? (sourceSnapshot.current?.source === source ? sourceSnapshot.current : undefined);
  const result = details ? ([details, feed.data ?? { items: [] as ApiWork[] }] as const) : undefined;
  const manifest = details?.manifest ?? {};
  const capabilities = (manifest.capabilities ?? {}) as Record<string, unknown>;
  const hasAccount = Boolean(details?.installed !== false && details?.enabled && manifest.account);
  // 读账号状态要访问一次站点，等列表有结果后再读，免得排在列表前面；用户打开账号或设置面板时立即读取。
  const accountDue = accountSite === source || managementOpened === source || (sourceInfo && prefs.ready &&
    (canLoadFeed ? Boolean(feed.data || feed.error || profile.error || check.issue) : manifest.category !== 'shortvideo'));
  const [accountReady, setAccountReady] = useState('');
  useEffect(() => { if (accountDue) setAccountReady(source); }, [accountDue, source]);
  const account = useSiteAccount(source, hasAccount && accountReady === source, accountVersion);
  useBackDismissable(accountSite === source && hasAccount, closeAccount);
  const network = manifest.network as { confirmation?: { selector?: string } } | undefined;

  const run = async (operation: 'enable' | 'update' | 'verify', body: Record<string, unknown>) => {
    setBusy(true);
    setMessage(t('正在提交…'));
    try {
      const value = await api.sourceAction(source, operation, body);
      if (value.status !== 'completed') throw new Error(t('服务端未确认操作完成'));
      setMessage(t('服务端状态：') + String(value.status));
    } catch (error) {
      setMessage(errorMessage(error));
    } finally {
      setBusy(false);
    }
  };

  const prepareUpdate = async () => {
    setBusy(true);
    setMessage('');
    try {
      const value = (await api.source(source)) as ReviewSource;
      if (!value.candidate) throw new Error(t('服务端未提供可信候选包'));
      setReview(value);
    } catch (error) {
      setMessage(errorMessage(error));
    } finally {
      setBusy(false);
    }
  };

  const confirmUpdate = async () => {
    if (!review) return;
    setBusy(true);
    try {
      const latest = (await api.source(source)) as ReviewSource;
      if (JSON.stringify([latest.version, latest.candidate]) !== JSON.stringify([review.version, review.candidate])) {
        setReview(latest);
        throw new Error(t('候选包或当前版本已变化，请重新审阅后确认'));
      }
      await run('update', {
        action: review.installed ? 'update' : 'install',
        expectedSha256: review.candidate?.sha256,
        expectedVersion: review.candidate?.version,
        expectedCurrentVersion: review.version ?? null,
        expectedCurrentSha256: review.installedSha256,
      });
      setReview(undefined);
    } catch (error) {
      setMessage(errorMessage(error));
    } finally {
      setBusy(false);
    }
  };

  const boards = Array.isArray(manifest.rankings) ? (manifest.rankings as Array<{ key: string; label: string }>) : [];
  const hasBrowseFilters = Boolean(selectedFeed?.options?.some(item => !directory?.keys.has(item.key))
    || Object.keys(selectedFeed?.commonFilters ?? {}).length);

  useEffect(() => {
    document
      .querySelector<HTMLElement>('.feed-tabs [aria-current="page"]')
      ?.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  }, [activeFeed]);

  const resultFilter = useResultFilters(source, manifest.type === 'voice', capabilities.previewContent === true, prefs.settings.hidePreviews===true);
  const sections = (feed.data?.sections ?? []).map(section => ({
    ...section, items: resultFilter.apply(section.items),
  })).filter(section => section.items.length);
  const ungrouped = resultFilter.apply(feed.data?.items ?? []);
  const sourceTitle = pluginText(manifest, String(manifest.name ?? source));
  const currentTab = authorView ? undefined : feeds.find((item) => item.key === activeFeed);
  const effectiveLayout = layoutOverride ?? defaultLayout(manifest, feed.data?.items);
  const viewQuery = layoutOverride ? '&view=' + layoutOverride : '';
  const filterCount = activeFilterCount(activeValues, declarations, directory?.keys)
    + Number(!!from) + Number(!!to) + resultFilter.count;
  const locallyEmpty = resultFilter.count > 0 && !sections.length && !ungrouped.length
    && Boolean(feed.data?.items.length || feed.data?.sections.some(section => section.items.length));
  const feedHref = (values: Record<string, unknown>, options: { directory?: boolean; clear?: boolean } = {}) => {
    const params = new URLSearchParams({ feed: activeFeed, filters: JSON.stringify(values) });
    if (layoutOverride) params.set('view', layoutOverride);
    if (options.directory) params.set('directory', '1');
    if (from && !options.clear) params.set('from', from);
    if (to && !options.clear) params.set('to', to);
    return '/source/' + encodeURIComponent(source) + '?' + params;
  };
  const clearFilters = () => {
    resultFilter.reset();
    const kept = Object.fromEntries(Object.entries(activeValues).filter(([key]) => directory?.keys.has(key)));
    if (from || to || Object.keys(kept).length !== Object.keys(activeValues).length) navigate(feedHref(kept, { clear: true }));
    setFilterDrawerOpen(false);
  };

  const clipHref = isShortVideoList ? (work: ApiWork) => {
    const query = new URLSearchParams(browseParams);
    query.delete('view');
    query.set('work', work.workId);
    const page = feed.data?.cardPages.get(JSON.stringify([work.source, work.workId]));
    const cursor = page && feed.data?.pageCursors.get(page);
    if (cursor) query.set('cursor', cursor);
    else query.delete('cursor');
    return '/source/' + encodeURIComponent(source) + '?' + query;
  } : undefined;

  if (!suppressFeed && details?.enabled && manifest.category === 'shortvideo' && !isShortVideoList) {
    return (
      <ShortVideoPage
        key={clipScope}
        source={source}
        manifest={manifest}
        collection={feed}
        items={[...sections.flatMap(section => section.items), ...ungrouped].filter(item => !item.blocked)}
        navigate={navigate}
        renderReader={renderEmbeddedReader}
      />
    );
  }

  return (
    <>
      <div className={!directoryOpen && sourceTitle.length > 12 ? 'source-toolbar long-source-title' : 'source-toolbar'}>
        <PageHeader
          title={sourceTitle}
          description={t(categoryLabels[String(manifest.category ?? '')] ?? '内容站点') + ' · ' + t(manifest.metadataOnly ? '资料站点' : '站点主页')}
        >
          {manifest.category === 'shortvideo' && isShortVideoList ? (
            <button type="button" className="chip" onClick={() => changeView()}>
              {t('短视频')}
            </button>
          ) : null}
          <button
            className="chip"
            onClick={() => {
              const panel = document.getElementById('source-management') as HTMLDetailsElement | null;
              if (panel) {
                panel.open = true;
                panel.querySelector('summary')?.focus();
                panel.scrollIntoView({ block: 'start' });
              }
            }}
          >
            <span className="mobile-browse-only"><NavigationIcon name="more" /></span><span className="browse-action-label">{t('更多')}</span>
          </button>
        </PageHeader>

        <div className="source-quick-actions" role="group" aria-label={t('站点工具')}>
          {directory && !directoryOpen && (
            <a className="chip" href={feedHref(activeValues, { directory: true })}
              onClick={event => navigateClick(event, navigate, event.currentTarget.getAttribute('href')!)}>
              <DirectoryLabel source={source} manifest={manifest} field={directory.item}
                choices={check.verified?.get(directory.item.key)} value={activeValues[directory.item.key]} />
            </a>
          )}
          {!authorView && !directoryOpen && (hasBrowseFilters || resultFilter.controls || filterCount > 0) ? (
            <button type="button" className="chip" onClick={() => setFilterDrawerOpen(true)}>
              <span className="mobile-browse-only"><NavigationIcon name="scope" /></span><span className="browse-action-label">{t('目录筛选与排序')}</span>{filterCount > 0 && ' · ' + filterCount}
            </button>
          ) : null}
          {capabilities.search === true || capabilities.metadataSearch === true ? (
            <a
              className="chip"
              href={'/search?source=' + encodeURIComponent(source) + viewQuery + (capabilities.search === true ? '' : '&scope=metadata')}
              aria-haspopup="dialog"
              onClick={(event) => {
                if (event.button !== 0 || event.metaKey || event.ctrlKey || event.altKey || event.shiftKey) return;
                event.preventDefault();
                setSearchOpened(true);
              }}
            >
              <span className="mobile-browse-only"><NavigationIcon name="/search" /></span><span className="browse-action-label">{t('站内搜索')}</span>
            </a>
          ) : null}
          {details?.enabled && details.installed !== false && capabilities.favorites === true &&
            <a className="chip" href={'/library?favoriteSite=' + encodeURIComponent(source)}
              onClick={event => navigateClick(event, navigate, event.currentTarget.getAttribute('href')!)}>{t('原站收藏')}</a>}
          {hasAccount ? (
            <button
              type="button"
              className="chip"
              onClick={openAccount}
            >
              {account.loggedIn ? t('管理账号') : t('站点登录')}
            </button>
          ) : null}
          {!directoryOpen && <><button
            type="button"
            className={`chip ${effectiveLayout === 'grid' ? 'active' : ''}`}
            aria-pressed={effectiveLayout === 'grid'}
            onClick={() => changeView('grid')}
          >
            <span className="mobile-browse-only"><NavigationIcon name="grid" /></span><span className="browse-action-label">{t('卡片视图')}</span>
          </button>
          <button
            type="button"
            className={`chip ${effectiveLayout === 'list' ? 'active' : ''}`}
            aria-pressed={effectiveLayout === 'list'}
            onClick={() => changeView('list')}
          >
            <span className="mobile-browse-only"><NavigationIcon name="list" /></span><span className="browse-action-label">{t('列表视图')}</span>
          </button></>}
        </div>
      </div>

      {suppressFeed ? (
        <p>
          <button className="chip" disabled={!prefs.ready} onClick={() => setLoadRequested(true)}>
            {t('加载站点作品')}
          </button>
        </p>
      ) : null}

      {sourceInfo?.enabled && browseLink && browseParams.get('authorQueue')==='1' && browseParams.get('author') ? <CollectAuthorQueue source={source} url={browseLink} author={browseParams.get('author')!}/> : null}
      {result ? (
        <>
          {authorView && !suppressFeed ? (
            <StateView loading={profile.loading} error={profile.error} read={{source, onRetry: () => refreshSource(v => v+1)}}>
              {profile.data && <AuthorProfile profile={profile.data} source={source} navigate={navigate} manifest={manifest} />}
            </StateView>
          ) : !authorView && feeds.length ? (
            <nav className="feed-tabs" aria-label={t('站点分区')}>
              {feeds.map((item) => {
                const href = '/source/' + encodeURIComponent(source) + '?feed=' + encodeURIComponent(item.key) + viewQuery;
                return (
                  <a
                    key={item.key}
                    className={activeFeed === item.key ? 'active' : ''}
                    aria-current={activeFeed === item.key ? 'page' : undefined}
                    href={href}
                    onClick={(event) => navigateClick(event, navigate, href)}
                  >
                    {pluginText(manifest, item.label)}
                  </a>
                );
              })}
            </nav>
          ) : null}
          {searchOpened && (
            <AdaptiveSheet open side="right" title={t('站内搜索与筛选')} closeLabel={t('关闭')} onClose={() => setSearchOpened(false)}>
              {capabilities.searchAuthors === true && <div className="action-row" role="group" aria-label={t('站内搜索')}>
                <button type="button" className="chip" aria-pressed={!authorMode} onClick={() => setAuthorMode(false)}>{t('作品')}</button>
                <button type="button" className="chip" aria-pressed={authorMode} onClick={() => setAuthorMode(true)}>{t('作者')}</button>
              </div>}
              {authorMode && capabilities.searchAuthors === true
                ? <AuthorSearch source={source} navigate={to => {setSearchOpened(false); navigate(to);}}
                    login={() => {setSearchOpened(false); openAccount();}} />
                : <SourceSearchForm key={source} source={source} manifest={manifest}
                    navigate={to => {setSearchOpened(false); navigate(to);}} view={layoutOverride} />}
            </AdaptiveSheet>
          )}
        </>
      ) : null}

      {filterDrawerOpen ? (
        <AdaptiveSheet
          open={filterDrawerOpen}
          side="right"
          title={t('目录筛选与排序')}
          closeLabel={t('关闭')}
          onClose={() => setFilterDrawerOpen(false)}
        >
          {resultFilter.controls}
          <h3>{t('站点条件')}</h3>
          <SourceSearchForm
            view={layoutOverride}
            key={'browse:' + source + (browseFeed ?? '') + (browseFilters ?? '')}
            source={source}
            manifest={manifest}
            navigate={navigate}
            browse
            onApplied={() => setFilterDrawerOpen(false)}
            onReapply={check.issue && check.retry}
          />
          {filterCount > 0 && <button type="button" className="chip" onClick={clearFilters}>{t('清除全部筛选')}</button>}
        </AdaptiveSheet>
      ) : null}

      {message ? <p role="status">{message}</p> : null}

      <StateView loading={state.loading && !details} error={state.error} empty={false}>
        {result ? (
          <>
            {!authorView && <div className="action-row source-actions">
              {capabilities.reverseSearch === true ? (
                <a
                  className="primary-link"
                  href={'/search?mode=reverse&source=' + encodeURIComponent(source) + '#reverse-search'}
                  onClick={(event) => navigateClick(event, navigate, event.currentTarget.getAttribute('href')!)}
                >
                  {t('以图搜图')}
                </a>
              ) : null}
              {capabilities.subscription === true ? (
                <a
                  className="secondary-link"
                  href={'/channel/' + encodeURIComponent(source)}
                  onClick={(event) => navigateClick(event, navigate, '/channel/' + encodeURIComponent(source))}
                >
                  {t('打开频道')}
                </a>
              ) : null}
              {capabilities.album === true && currentTab?.albumAvailable !== false ? (
                <a
                  className="secondary-link"
                  href={'/album/' + encodeURIComponent(source)}
                  onClick={(event) => navigateClick(event, navigate, '/album/' + encodeURIComponent(source))}
                >
                  {t('打开相册')}
                </a>
              ) : null}
              {capabilities.metadataSearch === true ? (
                <a
                  className="primary-link"
                  href={'/search?q=&scope=metadata&source=' + encodeURIComponent(source)}
                  onClick={(event) =>
                    navigateClick(event, navigate, '/search?q=&scope=metadata&source=' + encodeURIComponent(source))
                  }
                >
                  {t('搜索此站资料')}
                </a>
              ) : null}
              {boards.length ? (
                <nav className="source-directory" aria-label={t('站点榜单')}>
                  {boards.map((board) => (
                    <a
                      key={board.key}
                      href={'/rankings?source=' + encodeURIComponent(source) + '&board=' + encodeURIComponent(board.key)}
                      onClick={(event) => navigateClick(event, navigate, event.currentTarget.getAttribute('href')!)}
                    >
                      {pluginText(manifest, board.label)}
                    </a>
                  ))}
                </nav>
              ) : null}
            </div>}

            {canLoadFeed && capabilities.feed === true && feed.data && (cursor || browseCursor || feed.jumping || feed.data.lastPage > 1) && (
              <details className="detail-secondary" key={source + ':' + browseFeed}>
                <summary>{t('跳转指定页')}</summary>
                <form className="action-row" onSubmit={event => {
                  event.preventDefault();
                  const number = Number(new FormData(event.currentTarget).get('page'));
                  if (!loadingMore && Number.isSafeInteger(number) && number > 0) void feed.jump(number);
                }}>
                  <label className="reader-control-group">{t('页码')}
                    <input name="page" type="number" min="1" step="1" inputMode="numeric" required disabled={feed.jumping} />
                  </label>
                  <button className="chip" type="submit" disabled={loadingMore}>{t('跳转')}</button>
                  {feed.jumping && <button className="chip" type="button" onClick={feed.cancelJump}>{t('取消')}</button>}
                </form>
              </details>
            )}
            {locallyEmpty && <p role="status">
              {t('已加载的作品中没有符合条件的结果。')}{' '}
              <button type="button" className="chip" onClick={resultFilter.reset}>{t('清除本组')} · {t('当前结果')}</button>
            </p>}
            {authorView && !profile.data ? null : directoryOpen && selectedFeed ? !suppressFeed && (
              <SourceDirectory key={JSON.stringify([source, activeFeed, browseFilters])} source={source}
                manifest={manifest} feed={selectedFeed} initial={activeValues} open={values => navigate(feedHref(values))} />
            ) : !check.ready ? (
              <FilterCheckStatus check={check} label={directory?.keys.has(check.issue?.key ?? '') ? t('站点目录') : t('筛选')}
                edit={() => {
                  if (directory?.keys.has(check.issue?.key ?? '')) navigate(feedHref(activeValues, { directory: true }));
                  else setFilterDrawerOpen(true);
                }} />
            ) : capabilities.feed === true ? (
              <StateView
                loading={feed.loading}
                error={feed.data ? undefined : feed.error}
                read={{ source, onRetry: feed.retry }}
                empty={canLoadFeed && !locallyEmpty && !feed.loading && !feed.error && !cursor && !ungrouped.length && !sections.length}
              >
                {sections.map((section) => {
                  let sectionIndex: number | undefined;
                  try {
                    const [page, index] = JSON.parse(section.key);
                    if (page === 1) sectionIndex = index;
                  } catch {
                    /* ignore */
                  }
                  return effectiveLayout === 'list' ? (
                    <section
                      key={section.key}
                      id={sectionIndex === undefined ? undefined : 'section-' + source + '-' + sectionIndex}
                      tabIndex={-1}
                    >
                      <h2>{section.title}</h2>
                      <WorkGrid openHref={clipHref} firstAspect={feed.data?.aspect} items={section.items} view="list" navigate={navigate} cacheScope="cards" />
                    </section>
                  ) : (
                    <ContentShelf
                      key={section.key}
                      local
                      shelf={{ ...section, source, sectionIndex }}
                      navigate={navigate}
                      renderItem={(work) => <WorkCard openHref={clipHref?.(work)} coverAspect={feed.data?.aspect} work={work} navigate={navigate} cacheScope="cards" />}
                    />
                  );
                })}
                {ungrouped.length ? (
                  <>
                    <h2 className={currentTab && !sections.length ? 'sr-only' : undefined}>
                      {pluginText(manifest, currentTab?.label ?? t('内容列表'))}
                    </h2>
                    <WorkGrid openHref={clipHref} firstAspect={feed.data?.aspect} items={ungrouped} view={effectiveLayout} navigate={navigate} cacheScope="cards" />
                  </>
                ) : null}

              </StateView>
            ) : (
              <p className="muted">
                {capabilities.subscription ||
                capabilities.album ||
                capabilities.reverseSearch ||
                capabilities.search ||
                capabilities.metadataSearch ||
                boards.length
                  ? t('此站点不提供公开推荐，使用上方的可用入口浏览。')
                  : t('此来源不提供公开目录，可从已收藏作品或单条播放链接进入。')}
              </p>
            )}

            {feed.data && feed.error ? <StateView error={feed.error} read={{ source, onRetry: feed.retry }}>{null}</StateView> : null}
            {capabilities.feed === true && cursor && !feed.error ? (
              <>
              <div ref={sentinelRef} style={{ height: 1 }} aria-hidden="true" />
              <nav className="pagination" aria-label={t('列表分页')}>
                {moreError ? <>
                  <span role="status">{errorMessage(moreError)}</span>
                  <ReadVerification source={source} error={moreError} onRetry={() => void loadMore()} />
                </> : null}
                <button className="chip" disabled={loadingMore} onClick={() => void loadMore()}>
                  {loadingMore ? t('正在加载') : t(moreError ? '重试' : '加载更多')}
                </button>
              </nav>
              </>
            ) : null}
          </>
        ) : null}
      </StateView>

      {result ? (
        // 展开后再读取设置。
        <details key={'management:' + source} id="source-management" className="browse-tools source-management-tools"
          onToggle={(event) => { if (event.currentTarget.open) setManagementOpened(source); }}>
          <summary>{t('站点设置')}</summary>
          <SourceStatus source={result[0]} manifest={manifest} />
          <div className="action-row">
            <button
              className="secondary-link"
              disabled={busy}
              onClick={() => void run('enable', { enabled: !result[0].enabled })}
            >
              {result[0].enabled ? t('停用站点') : t('启用站点')}
            </button>
            <button className="secondary-link" disabled={busy} onClick={() => void prepareUpdate()}>
              {details?.installed === false ? t('安装') : t('更新')}
            </button>
            <button
              className="secondary-link"
              disabled={busy || details?.installed === false}
              onClick={async () => {
                const current = result[0].version ?? manifest.version;
                const target = result[0].rollbackVersion;
                const name = String(manifest.name || source);
                const ok = await confirmAction({
                  title: t('回滚到上一可用插件版本？'),
                  description: [name === source ? source : name + ' (' + source + ')',
                    t('当前版本：') + (current ?? t('未知')), t('→ 目标版本：') + (target ?? t('未知'))].join('  '),
                  confirmLabel: t('回滚'),
                  danger: true,
                });
                if (ok) void run('update', { action: 'rollback', expectedCurrentVersion: current ?? null, expectedVersion: target ?? null });
              }}
            >
              {t('回滚')}
            </button>
            {typeof manifest.homepage === 'string' ? (
              <a className="secondary-link" href={manifest.homepage} target="_blank" rel="noreferrer">
                {t('打开原站')}
              </a>
            ) : null}
            {network?.confirmation ? (
              <button
                className="secondary-link"
                disabled={busy}
                onClick={() => void run('verify', { url: manifest.homepage, selector: network.confirmation?.selector })}
              >
                {t('验证站点')}
              </button>
            ) : null}
          </div>

          {review ? (
            <SourcePackageReview
              item={review}
              action={review.installed ? 'update' : 'install'}
              busy={busy}
              onConfirm={() => void confirmUpdate()}
              onCancel={() => {
                setReview(undefined);
                setMessage(t('已取消审阅，未提交安装或更新请求'));
              }}
            />
          ) : null}

          {details?.installed !== false && managementOpened === source ? (
            <SourceManagement
              key={source}
              source={source}
              manifest={manifest}
              enabled={details?.enabled === true}
              onOpenAccount={hasAccount ? openAccount : undefined}
              account={account}
              managedVersion={managedVersion}
            />
          ) : null}
        </details>
      ) : null}

      {accountSite === source && hasAccount && <SourceAccountSheet
        key={source}
        source={source}
        manifest={manifest}
        account={account}
        onClose={closeAccount}
        onRefresh={() => refreshAccount(v => v + 1)}
        onUpdated={managed => {
          refreshAccount(v => v + 1);
          if (managed) refreshManaged(v => v + 1);
          feed.retry();
        }}
      />}
    </>
  );
}
