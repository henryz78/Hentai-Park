// 从地址栏恢复搜索条件，分别处理分组与混合分页。人工验证完成后只更新失败来源。
import { knownTranslations, normalizeSearchTranslation, searchTargets } from '../search-language.js';
import { resetDependents } from '../shared/filter-dependencies.js';
import { FilterCheckStatus } from '../source-directory.js';
import { activeFilterCount, filterPreset, useVerifiedFilters, type SourceFilterDeclaration } from '../shared/source-options.js';
import { useResultFilters } from '../result-filters.js';
import { useContext, useEffect, useId, useMemo, useRef, useState } from 'react';
import { AdaptiveSheet, Button, StatusMessage } from '@hentai-park/design-system';
import type { WorkTag } from '@hentai-park/domain-model';
import {
  // 仅展示协议允许的错误码，未知异常不复制异常正文。
  diagnosticCode,
  // 从结构化诊断提取已验证的网络原因和上游状态。
  toPluginError,
} from '@hentai-park/source-contract';
import {
  // 反搜服务目录需要合并分页。
  allPages,
  // 聚合搜索和单站重试共用请求入口。
  api,
  expiredCursor,
  // 搜索结果与访问缓存使用同一种作品结构。
  type ApiWork,
  // 按反搜服务归类图片匹配结果。
  type ReverseMatch,
  // 将错误码映射到现有本地化提示。
  request,
  requestErrorMessage,
} from '../api.js';
import { SourceCatalog, SourceNames, navigateClick, searchSelectionQuery } from '../app/app-context.js';
import { ContentShelf, categoryLabels } from '../browse-ui.js';
import { CoverImage } from '../cover-image.js';
import { t } from '../i18n.js';
import { useSharedState } from '../native.js';
import { PageHeader, StateView, errorMessage, useAsync } from '../page-ui.js';
import { SourceSearchForm, withinWorkDates } from './source-page.js';
import { usePreferences } from '../preferences.js';
import { ReverseHistory } from '../reverse-history.js';
import { defaultLayout, useBrowseView, useCardReturn } from '../shared/browse-view.js';
import { SearchScope, searchable } from '../search-scope.js';
import {
  // 在失败的站点旁打开人工验证，完成后只重读该站。
  ReadVerification,
  // 从同站多个关键词的结果中选择服务端允许验证的一项。
  verificationIdOf,
} from '../source-login-controls.js';
import { ImageCropModal } from '../shared/image-crop-modal.js';
import { MediaLightboxModal, type LightboxMediaItem } from '../shared/media-lightbox.js';
import { forgetLastSearch, useLastSearch } from '../shared/recent-search.js';
import { SearchBox } from '../shared/search-combobox.js';
import { DiscoveryTitle } from '../discovery-translation.js';
import { WorkCard, WorkGrid } from '../shared/work-card.js';

async function normalizeSearchImage(file: File, signal: AbortSignal) {
  if (!['image/png', 'image/jpeg', 'image/webp', 'image/gif'].includes(file.type) || file.size > 32_000_000) {
    throw new Error(t('请选择不超过32MB的PNG、JPEG、WebP或GIF图片'));
  }
  const bitmap = await createImageBitmap(file);
  try {
    let scale = Math.min(1, 1600 / Math.max(bitmap.width, bitmap.height));
    for (let attempt = 0; attempt < 12; attempt++) {
      if (signal.aborted) throw new DOMException(t('已取消'), 'AbortError');
      const canvas = document.createElement('canvas');
      canvas.width = Math.max(1, Math.round(bitmap.width * scale));
      canvas.height = Math.max(1, Math.round(bitmap.height * scale));
      const context = canvas.getContext('2d');
      if (!context) throw new Error(t('浏览器无法处理图片'));
      context.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
      const blob = await new Promise<Blob>((resolve, reject) =>
        canvas.toBlob((value) => (value ? resolve(value) : reject(new Error(t('图片编码失败')))), 'image/png'),
      );
      if (blob.size <= 1_800_000) {
        const bytes = new Uint8Array(await blob.arrayBuffer());
        let encoded = '';
        for (let index = 0; index < bytes.length; index += 8192) {
          encoded += String.fromCharCode(...bytes.subarray(index, index + 8192));
        }
        return btoa(encoded);
      }
      scale *= 0.75;
    }
    throw new Error(t('图片无法缩减到上传大小限制，请换一张图片'));
  } finally {
    bitmap.close();
  }
}

const reverseGroups = [['general', '通用'], ['gallery', '本子'], ['anime', '里番'], ['jav', 'JAV']] as const;

export function ReverseSearch({ navigate, standalone = false }: { navigate: (to: string) => void; standalone?: boolean }) {
  const sourceNames = useContext(SourceNames);
  const services = useAsync(() => allPages(api.sources), []);
  const picker = useRef<HTMLInputElement>(null);
  const [serviceInfo, setServiceInfo] = useState<{name: string; note: string}>();
  const [source, setSource] = useState(
    new URLSearchParams(window.location.search).get('mode') === 'reverse'
      ? new URLSearchParams(window.location.search).get('source') ?? ''
      : '',
  );
  const [rawCropFile, setRawCropFile] = useState<File>();
  const [file, setFile] = useState<File>();
  const [preview, setPreview] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [items, setItems] = useState<ReverseMatch[]>([]);
  const [activeService, setActiveService] = useState<string>();
  const [error, setError] = useState('');
  const [lightbox, setLightbox] = useState<{ items: LightboxMediaItem[]; index: number; title: string }>();
  const controller = useRef<AbortController | undefined>(undefined);
  const generation = useRef(0);
  const [chosenSources, setChosenSources] = useState<string[]>([]);
  const [cursors, setCursors] = useState(new Map<string, string | null>());

  const available = (services.data ?? []).filter(
    (item) => item.installed !== false && item.enabled && (item.manifest?.capabilities as Record<string, boolean> | undefined)?.reverseSearch === true,
  );

  const cancel = () => {
    generation.current++;
    controller.current?.abort();
    setBusy(false);
  };

  useEffect(
    () => () => {
      controller.current?.abort();
      generation.current++;
    },
    [],
  );

  useEffect(() => {
    if (!file) {
      setPreview(undefined);
      return;
    }
    const url = URL.createObjectURL(file);
    setPreview(url);
    return () => URL.revokeObjectURL(url);
  }, [file]);

  const selected = available.map(item => item.source).filter(key => chosenSources.includes(key) || key === source);
  const resultServices = available.filter(item => cursors.get(item.source) || items.some(row => row.source === item.source));
  const currentService = resultServices.find(item => item.source === activeService)?.source ?? resultServices[0]?.source;

  const resetResults = () => {
    cancel();
    setCursors(new Map());
    setItems([]);
    setActiveService(undefined);
    setError('');
    setMessage('');
    setLightbox(undefined);
  };

  const acceptPreparedFile = async (next: File) => {
    const id = ++generation.current;
    controller.current?.abort();
    setBusy(false);
    if (!['image/png', 'image/jpeg', 'image/webp', 'image/gif'].includes(next.type)) {
      setError(t('请选择PNG、JPEG、WebP或GIF图片'));
      return;
    }
    try {
      const bitmap = await createImageBitmap(next);
      bitmap.close();
      if (id !== generation.current) return;
      resetResults();
      setFile(next);
    } catch {
      if (id === generation.current) setError(t('浏览器无法处理图片'));
    }
  };

  const paste = async () => {
    try {
      for (const item of await navigator.clipboard.read()) {
        const type = item.types.find(type => type.startsWith('image/'));
        if (type) {
          await acceptPreparedFile(new File([await item.getType(type)], 'clipboard', {type}));
          return;
        }
      }
    } catch { /* Browsers may restrict clipboard access. */ }
    setError(t('剪贴板没有可粘贴的图片'));
  };

  const selectGroup = (keys: string[]) => {
    resetResults();
    setSource('');
    setChosenSources(keys.every(key => selected.includes(key))
      ? selected.filter(key => !keys.includes(key)) : [...new Set([...selected, ...keys])]);
  };

  const selectButton = (keys: string[], label: string) => {
    const count = keys.filter(key => selected.includes(key)).length;
    const action = t(count === keys.length ? '取消全选' : '全选');
    return <button className="reverse-toggle" disabled={busy}
      aria-label={[action, label, count + ' / ' + keys.length].join(' · ')}
      onClick={() => selectGroup(keys)}>{action} · <bdi>{count}/{keys.length}</bdi></button>;
  };

  const submit = async (more = false) => {
    const cursor = currentService && cursors.get(currentService);
    if (more ? !cursor : (!file || !selected.length)) return;
    cancel();
    const id = ++generation.current;
    const abort = new AbortController();
    controller.current = abort;
    setBusy(true);
    setError('');
    setMessage(t('正在处理本次反搜…'));
    if (!more) {
      setItems([]);
      setActiveService(undefined);
      setCursors(new Map());
    }
    try {
      const contentBase64 = more ? '' : await normalizeSearchImage(file!, abort.signal);
      const next = more ? new Map(cursors) : new Map<string, string | null>();
      const pending = more ? [currentService!] : selected;
      const settled = await Promise.allSettled(
        pending.map(async (src) => ({
          source: src,
          result: await api.reverseSearch(
            more ? { cursor: cursor! } : { source: src, contentBase64, mimeType: 'image/png' },
            abort.signal,
          ),
        })),
      );
      if (id !== generation.current || abort.signal.aborted) return;
      const fresh: ReverseMatch[] = [];
      const failures: string[] = [];
      for (const [index, result] of settled.entries()) {
        if (result.status === 'fulfilled') {
          fresh.push(...result.value.result.items);
          next.set(result.value.source, result.value.result.page.nextCursor);
        } else {
          failures.push(pending[index] + ': ' + errorMessage(result.reason));
        }
      }
      setItems((value) => (more ? [...value, ...fresh] : fresh));
      setCursors(next);
      setError(failures.join(' · '));
      setMessage(fresh.length ? t('已返回出处候选，请核对原站信息。') : t('该服务没有找到匹配候选。'));
    } catch (reason) {
      if (id === generation.current && !abort.signal.aborted) {
        setError(errorMessage(reason));
        setMessage('');
      }
    } finally {
      if (id === generation.current) setBusy(false);
    }
  };

  const safeUrl = (value?: string) => {
    try {
      const url = new URL(value ?? '');
      return ['http:', 'https:'].includes(url.protocol) && !url.username && !url.password ? url.toString() : undefined;
    } catch {
      return undefined;
    }
  };

  return (
    <section
      className="reverse-search"
      tabIndex={0}
      aria-label={t('图片反搜')}
      onDragOver={(event) => event.preventDefault()}
      onDrop={(event) => {
        event.preventDefault();
        const next = event.dataTransfer.files[0];
        if (next) void acceptPreparedFile(next);
      }}
      onPaste={(event) => {
        const next = Array.from(event.clipboardData.files).find((item) => item.type.startsWith('image/'));
        if (next) {
          event.preventDefault();
          void acceptPreparedFile(next);
        }
      }}
    >
      {standalone ? (
        <PageHeader title={t('图片反搜')} description={t('从截图或插画查找出处，再用作品名或番号搜索资源')} />
      ) : (
        <header>
          <h2>{t('寻找图片出处')}</h2>
          <p>{t('从截图或插画查找出处，再用作品名或番号搜索资源')}</p>
        </header>
      )}
      <input hidden ref={picker} type="file" accept="image/png,image/jpeg,image/webp,image/gif"
        onChange={event => {
          const next = event.target.files?.[0];
          if (next) void acceptPreparedFile(next);
          event.target.value = '';
        }} />
      <p id="reverse-privacy">{t('点击搜索后，图片会经本实例上传至所选服务。请勿上传私人或敏感图片。')}</p>
      <button className="reverse-picker" aria-describedby="reverse-privacy" aria-label={t('选择图片')} onClick={() => picker.current?.click()}>
        {preview ? <img className="reverse-preview" src={preview} alt={t('本次反搜图片预览')} /> : <>
          <svg width="40" height="40" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" aria-hidden="true">
            <rect x="3" y="4" width="18" height="16" rx="3"/><circle cx="9" cy="9" r="1.5"/>
            <path d="m4 18 5-5 3 3 4-5 5 6" strokeLinejoin="round"/>
          </svg>
          <strong>{t('选择图片')}</strong>
          <small>{t('支持截图、插画和照片')}</small>
        </>}
      </button>
      <div className="reverse-tools">
        <button className="reverse-toggle" onClick={() => void paste()}>{t('粘贴图片')}</button>
        {file && <>
          <button className="reverse-toggle" onClick={() => setRawCropFile(file)}>{t('裁剪图片')}</button>
          <button className="reverse-toggle" onClick={() => {resetResults(); setFile(undefined);}}>{t('移除图片')}</button>
        </>}
        <ReverseHistory file={file} source={selected[0]} onLoadFile={(f) => void acceptPreparedFile(f)} />
      </div>
      {available.length > 0 && <>
        <div className="reverse-heading">
          {standalone ? <h2>{t('选择服务（可多选）')}</h2> : <h3>{t('选择服务（可多选）')}</h3>}
          {selectButton(available.map(item => item.source), t('选择服务（可多选）'))}
        </div>
        {reverseGroups.map(([group, label]) => {
          const members = available.filter(item => {
            const category = item.manifest?.reverseSearchCategory;
            return (reverseGroups.some(([key]) => key === category) ? category : 'general') === group;
          });
          if (!members.length) return null;
          return <section className="reverse-group" key={group}>
            {members.length < available.length && (
              <div className="reverse-heading">
                {standalone ? <h3>{t(label)}</h3> : <h4>{t(label)}</h4>}
                {selectButton(members.map(item => item.source), t(label))}
              </div>
            )}
            <div className="reverse-engines">{members.map(({source: key, manifest}) => {
              const checked = selected.includes(key);
              const name = String(manifest?.name ?? key);
              const note = [typeof manifest?.description === 'string' && manifest.description,
                (manifest?.network as {vpnHint?: boolean})?.vpnHint && t('在中国大陆访问可能需要 VPN 或代理')].filter(Boolean).join(' · ');
              return <button key={key} aria-pressed={checked} title={note || undefined} disabled={busy}
                onContextMenu={event => {if (note) {event.preventDefault(); setServiceInfo({name, note});}}}
                onClick={() => selectGroup([key])}>
                <span aria-hidden="true">{checked ? '✓' : ''}</span>{name}
              </button>;
            })}</div>
          </section>;
        })}
        {busy ? <button onClick={() => {cancel(); setMessage(t('本次反搜已取消，可重新提交。'));}}>{t('取消反搜')}</button>
          : <button className="primary-link" disabled={!file || !selected.length} onClick={() => void submit()}>{t('开始反搜')}</button>}
      </>}
      {serviceInfo && <AdaptiveSheet open title={serviceInfo.name} closeLabel={t('关闭')} onClose={() => setServiceInfo(undefined)}>
        <p>{serviceInfo.note}</p>
      </AdaptiveSheet>}

      <ImageCropModal
        file={rawCropFile}
        open={Boolean(rawCropFile)}
        onCancel={() => setRawCropFile(undefined)}
        onConfirm={(cropped) => {
          setRawCropFile(undefined);
          void acceptPreparedFile(cropped);
        }}
      />

      {services.error ? (
        <StatusMessage tone="danger" title={t('反搜服务读取失败')}>
          {errorMessage(services.error)}
        </StatusMessage>
      ) : !services.loading && !available.length ? (
        <StatusMessage title={t('暂无可用反搜服务')}>
          {t('请先在站点管理中安装并启用支持图片反搜的服务。')}
          <a href="/sources" onClick={event => navigateClick(event, navigate, '/sources')}>{t('站点管理')}</a>
        </StatusMessage>
      ) : null}
      {message ? <p role="status">{message}</p> : null}
      {error ? (
        <StatusMessage tone="danger" title={t('反搜失败')}>
          {error}
        </StatusMessage>
      ) : null}

      {currentService ? (
        <div className="reverse-results">
          {resultServices.length > 1 && <div className="reverse-engines">
            {resultServices.map(({source, manifest}) => <button key={source} disabled={busy}
              aria-pressed={currentService === source} onClick={() => setActiveService(source)}>
              {String(manifest?.name ?? sourceNames[source] ?? source)}
            </button>)}
          </div>}
          {items.filter(item => item.source === currentService).map((item, index) => {
            const href = item.keyword ? '/search?q=' + encodeURIComponent(item.keyword) + '&scope=all' : undefined;
            const original = safeUrl(item.url);
            return (
              <article className="feed-item" key={item.source + ':' + index}>
                <h3><DiscoveryTitle text={item.title} /></h3>
                <p>
                  {sourceNames[item.source] ?? item.source}
                  {item.similarity === undefined ? '' : t(' · 相似度 ') + item.similarity + '%'}
                  {item.uncertain ? t(' · 匹配结果不确定') : ''}
                </p>
                {item.description ? <p><DiscoveryTitle text={item.description} /></p> : null}
                {item.episode !== undefined ? (
                  <p>
                    {t('集数：')}
                    {item.episode}
                  </p>
                ) : null}
                {item.from !== undefined || item.to !== undefined ? (
                  <p>
                    {t('时间片段：')}
                    {item.from ?? t('未知')}–{item.to ?? t('未知')}
                    {t('秒')}
                  </p>
                ) : null}
                <div className="action-row">
                  {href ? (
                    <a className="chip" href={href} onClick={(event) => navigateClick(event, navigate, href)}>
                      {t('继续搜索：')}
                      {item.keyword}
                    </a>
                  ) : null}
                  {original ? (
                    <a className="chip" href={original} target="_blank" rel="noreferrer">
                      {t('打开原站信息')}
                    </a>
                  ) : null}
                </div>
                {item.images?.length ? (
                  <div className="reverse-candidate-images">
                    {item.images.map((image, imageIndex) => (
                      <figure key={imageIndex} className="reverse-candidate-image">
                        <div className="preview-target">
                          <CoverImage authorization={image.mediaAuthorization} alt="" />
                          <button
                            type="button"
                            className="work-preview-button"
                            aria-label={image.label || t('候选相关图片')}
                            aria-haspopup="dialog"
                            onClick={() =>
                              setLightbox({
                                title: item.title,
                                index: imageIndex,
                                items: item.images!.map((img, i) => ({
                                  id: String(i),
                                  type: 'image',
                                  authorization: img.mediaAuthorization,
                                  caption: img.label,
                                })),
                              })
                            }
                          />
                        </div>
                        <figcaption>
                          {image.label ?? t('相关图片')}
                          {image.similarity === undefined ? '' : ' · ' + image.similarity + '%'}
                        </figcaption>
                      </figure>
                    ))}
                  </div>
                ) : null}
                {item.details ? (
                  <details>
                    <summary>{t('原站信息')}</summary>
                    <pre className="diagnostics" tabIndex={0} role="region" aria-label={t('详细信息')}>
                      {JSON.stringify(item.details, null, 2)}
                    </pre>
                  </details>
                ) : null}
              </article>
            );
          })}
        </div>
      ) : null}
      {currentService && cursors.get(currentService) ? (
        <button className="chip" disabled={busy} onClick={() => void submit(true)}>
          {t('查看全部结果')}
        </button>
      ) : null}

      {lightbox ? (
        <MediaLightboxModal
          open={Boolean(lightbox)}
          title={lightbox.title}
          items={lightbox.items}
          index={lightbox.index}
          onIndexChange={(next) => setLightbox((prev) => (prev ? { ...prev, index: next } : prev))}
          onClose={() => setLightbox(undefined)}
        />
      ) : null}
    </section>
  );
}

type SearchStatus = { source: string; status: string; code?: string; details?: unknown };
type SearchBatch = {
  keywords?: string[];
  items: ApiWork[];
  sources: SearchStatus[];
  nextCursor?: string | null;
};

/** 同站的多个关键词、多个分页都可能失败。每站仅显示一次重试，保留不同的安全诊断。 */
function searchFailures(statuses: SearchStatus[]) {
  const failures = new Map<string, Set<string>>();
  for (const status of statuses) {
    if (status.status !== 'error' || status.code === 'CANCELLED') continue;
    const code = diagnosticCode(status.code, 'UNKNOWN');
    const details = toPluginError({ code, details: status.details }).details;
    const reason = details?.reason;
    const message = (status.details as { verificationRetry?: boolean } | undefined)?.verificationRetry
      ? t('验证后重新读取时，原站再次要求验证。')
      : code === 'UNKNOWN' ? t('未知错误') : requestErrorMessage(code, reason);
    const label = [code, reason !== code && reason, details?.status].filter(Boolean).join(' · ');
    const errors = failures.get(status.source) ?? new Set<string>();
    errors.add(message + ' (' + label + ')');
    failures.set(status.source, errors);
  }
  return failures;
}

/** 首次加载与重试使用相同的单站分页大小及查询条件，混合游标不能交给单站使用。 */
async function queryGroup(
  source: string,
  params: Parameters<typeof api.search>[0],
  signal: AbortSignal,
): Promise<SearchBatch> {
  const result = await api.search({ ...params, source, limit: 12 }, signal);
  return {
    keywords: params.keywords,
    items: result.items,
    sources: Array.isArray(result.sources) ? result.sources : [],
    nextCursor: result.page?.nextCursor,
  };
}

/** 全部失败时 HTTP 主错误可能来自另一个站点或关键词，按服务端提供的分项恢复。 */
function failedSources(error: unknown, source?: string): SearchStatus[] {
  const failure = error as { code?: string; details?: unknown } | null;
  const rows = (failure?.details as { sources?: unknown } | undefined)?.sources;
  if (Array.isArray(rows)) {
    const statuses = rows.filter((row): row is SearchStatus =>
      row?.status === 'error' && typeof row.source === 'string' && (!source || source === row.source));
    if (statuses.length) return statuses;
  }
  return source ? [{ source, status: 'error', code: diagnosticCode(failure?.code, 'UNKNOWN'), details: failure?.details }] : [];
}

type SearchVisit = SearchBatch & { groups?: Map<string, SearchBatch> };
const searchVisits = new Map<string, SearchVisit>();
for (const event of ['hp:session-rotated', 'hp:unauthorized', 'hp:app-locked', 'hp:browse-invalidated']) {
  window.addEventListener(event, () => searchVisits.clear());
}

function visitKey(filters: string) {
  const token = history.state?.hpSearchVisit;
  const url = new URL(location.href);
  url.searchParams.delete('view');
  return token ? JSON.stringify([token, url.href, filters]) : undefined;
}

function ensureVisitKey(filters: string) {
  if (!history.state?.hpSearchVisit) {
    const token = Array.from(crypto.getRandomValues(new Uint32Array(4))).join('-');
    history.replaceState({ ...history.state, hpSearchVisit: token }, '');
  }
  return visitKey(filters)!;
}

function saveVisit(key: string, visit: SearchVisit) {
  searchVisits.set(key, visit);
  if (searchVisits.size > 32) searchVisits.delete(searchVisits.keys().next().value!);
}

export function SearchPage({
  search,
  selection,
  initialKeywords,
  initialQuery,
  initialScope,
  initialSource,
  initialCursor,
  initialLimit,
  initialFilters: routeFilters,
  navigate,
}: {
  search: string;
  selection: string;
  initialKeywords: string;
  initialQuery: string;
  initialScope: string;
  initialSource: string;
  initialCursor: string;
  initialLimit: number;
  initialFilters: string;
  navigate: (to: string) => void;
}) {
  const scopeDescriptionId = useId();
  const shared = useSharedState();
  const sourceCatalog = useContext(SourceCatalog);
  const sourceNames = useContext(SourceNames);
  const dateParams = new URLSearchParams(search);
  useEffect(() => {
    if (!shared.incognito) return;
    searchVisits.clear();
    return () => { searchVisits.clear(); };
  }, [shared.incognito, search]);
  const prefs = usePreferences();
  const presets = (prefs.settings.rememberedFilters ?? {}) as Record<string,string>;
  const manifest = sourceCatalog.data?.find(item => item.source === initialSource)?.manifest;
  const declarations: SourceFilterDeclaration[] = Array.isArray(manifest?.searchFilters) ? manifest.searchFilters : [];
  const applied = initialSource && !['from','to','filters'].some(key => dateParams.has(key)) ?
    filterPreset(new URLSearchParams(presets[JSON.stringify([initialSource, null])]), declarations) : dateParams;
  const initialFilters = routeFilters || applied.get('filters') || '';
  const filterPanel = useRef<HTMLDetailsElement>(null);
  const [filterOpened, setFilterOpened] = useState(false);
  const parsedFilters = useMemo(() => {
    if (!initialFilters) return undefined;
    try {
      const value = JSON.parse(initialFilters);
      if (value && typeof value === 'object' && !Array.isArray(value)) return value as NonNullable<WorkTag['filters']>;
    } catch { /* The request effect reports the invalid address and offers to clear it. */ }
    return null;
  }, [initialFilters]);
  const from = applied.get('from') ?? '';
  const to = applied.get('to') ?? '';
  const sourceLabel = (id: string) => sourceNames[id] ?? id;
  const groupBatches = useRef(new Map<string, SearchBatch>());
  const fanOut = !initialSource && !initialCursor;
  const awaitingCatalog = (sourceCatalog.loading && !sourceCatalog.data) || (!prefs.ready && !prefs.error);
  const excluded = Array.isArray(prefs.settings.aggregateExcluded) ? prefs.settings.aggregateExcluded : [];
  const [execution, setExecution] = useState(0);
  const check = useVerifiedFilters({
    enabled: !awaitingCatalog && Boolean(initialSource && manifest), source: initialSource,
    keyword: initialQuery, options: declarations, values: parsedFilters ?? {}, version: [execution, manifest?.version],
  });
  const { current, change: setViewInUrl } = useBrowseView();
  const override = current === 'list' || current === 'grid' ? current : undefined;
  const parsedSelection = JSON.parse(selection) as { sources?: string[]; mediaKind?: string; category?: string };
  const candidates = searchable(sourceCatalog.data ?? [], initialScope);
  const eligibleMultiSources = candidates.filter(item => !excluded.includes(item.source)
    && (!parsedSelection.sources?.length || parsedSelection.sources.includes(item.source))
    && (!parsedSelection.category || item.manifest?.category === parsedSelection.category)).map(item => item.source);
  const emptyScope = !initialSource && !awaitingCatalog && !eligibleMultiSources.length;
  const automatic = initialScope !== 'metadata' && prefs.settings.autoTranslateSearch === true && prefs.settings.contentTranslationEnabled === true &&
    prefs.settings.incognito !== true && shared.incognito === false;
  const cacheScope = (target?: string) => JSON.stringify([
    initialFilters, automatic, prefs.settings.incognito === true, target || [...eligibleMultiSources].sort(),
  ]);
  const requestScope = cacheScope(initialSource);
  const previous = shared.incognito && !initialQuery && !routeFilters ? undefined : searchVisits.get(visitKey(requestScope) ?? '');
  const [nextCursor, setNextCursor] = useState<string | null | undefined>(previous?.nextCursor);
  const [loadedResults, setResults] = useState<ApiWork[]>(previous?.items ?? []);
  const view = override ?? (initialSource ? defaultLayout(manifest, loadedResults) : 'grouped');
  const resultFilter = useResultFilters(initialSource, manifest?.type === 'voice',
    (manifest?.capabilities as Record<string, unknown> | undefined)?.previewContent === true);
  const dated = loadedResults.filter(work => !(from || to) || withinWorkDates(work, from, to));
  const visible = resultFilter.apply(dated);
  const rank = (work: ApiWork) => {
    const terms = ((previous?.groups ?? groupBatches.current).get(work.source)?.keywords ?? [initialQuery]).filter(Boolean);
    const title = work.title.toLowerCase();
    const tags = (work.tags ?? []).map(tag => (tag.label + ' ' + (tag.keyword ?? '')).toLowerCase());
    if (terms.some(term => work.workId === term || title === term.toLowerCase())) return 0;
    return terms.some(term => title.includes(term.toLowerCase()) || tags.some(tag => tag.includes(term.toLowerCase()))) ? 1 : 2;
  };
  const results = fanOut ? visible.map(work => ({work, priority:rank(work)}))
    .sort((a,b) => a.priority-b.priority).map(row => row.work) : visible;
  const locallyEmpty = !results.length && dated.length > 0 && resultFilter.count > 0;
  const [sourceResults, setSourceResults] = useState<SearchStatus[]>(
    previous?.sources ?? [],
  );
  const [loading, setLoading] = useState(false);
  const [streamingProgress, setStreamingProgress] = useState<{ done: number; total: number }>();
  const [error, setError] = useState<unknown>();
  const [cancelled, setCancelled] = useState(false);
  const generation = useRef(0);
  const abortRef = useRef<AbortController | null>(null);

  useCardReturn(results.length > 0 && !loading);

  useEffect(() => {
    abortRef.current?.abort();
    setCancelled(false);
    setNextCursor(previous?.nextCursor);
    setError(undefined);
    setStreamingProgress(undefined);
    setResults(previous?.items ?? []);
    setSourceResults(previous?.sources ?? []);
    groupBatches.current = previous?.groups ?? new Map();
    if (!check.ready || awaitingCatalog) {
      setLoading(awaitingCatalog);
      return;
    }
    if (emptyScope || !prefs.ready || !sourceCatalog.data) {
      setResults([]);
      setSourceResults([]);
      setLoading(false);
      if (prefs.error || sourceCatalog.error) setError(sourceCatalog.error || new Error(prefs.error));
      return;
    }
    if (previous) {
      setLoading(false);
      return () => abortRef.current?.abort();
    }
    const filters = parsedFilters;
    if (filters === null) {
      setError(new Error(t('URL筛选条件无效，请清除筛选后重试')));
      setLoading(false);
      return;
    }
    if (!initialQuery.trim() && (!filters || !Object.keys(filters).length)) {
      setLoading(false);
      return;
    }
    let keywords: string[] | undefined;
    try {
      if (initialKeywords) {
        const values = JSON.parse(initialKeywords);
        if (
          !Array.isArray(values) ||
          values.length > 8 ||
          values.some((value) => typeof value !== 'string' || !value || value.length > 512)
        ) {
          throw Error();
        }
        keywords = values;
      }
    } catch {
      setError(new Error(t('多语言关键词无效')));
      setLoading(false);
      return;
    }

    const searchKey = ensureVisitKey(requestScope);
    const controller = new AbortController();
    abortRef.current = controller;
    const current = ++generation.current;
    // Acquire the same per-site batches for every aggregate layout.
    if (fanOut) {
      setLoading(true);
      setStreamingProgress({ done: 0, total: eligibleMultiSources.length });
      const accumulatedItems: ApiWork[] = [];
      const accumulatedSources: SearchStatus[] = [];
      let idx = 0;
      let done = 0;
      const translations = new Map<string, Promise<string | undefined>>();
      const siteTerms = async (source: string) => {
        if (keywords || !automatic) return keywords;
        const lang = candidates.find(item => item.source === source)?.manifest?.language;
        const locales = searchTargets(initialQuery, typeof lang === 'string' ? lang : '');
        const additions = await Promise.all(locales.map(locale => {
          const known = knownTranslations[initialQuery.trim()]?.[locale];
          if (known) return known;
          if (!translations.has(locale)) {
            translations.set(locale, request<{translations:Record<string,string>}>('/api/v1/search/translate', {
              method:'POST', body:JSON.stringify({text:initialQuery, locales:[locale], confirmed:true, automatic:true}),
              signal:controller.signal,
            }).then(response => normalizeSearchTranslation(response.translations[locale], locale)).catch(() => undefined));
          }
          return translations.get(locale);
        }));
        const terms = [initialQuery];
        for (const word of additions) if (word && !terms.some(t => t.toLowerCase() === word.toLowerCase())) terms.push(word);
        return terms.length > 1 ? terms : undefined;
      };
      const runWorker = async () => {
        while (idx < eligibleMultiSources.length && !controller.signal.aborted) {
          const src = eligibleMultiSources[idx++]!;
          try {
            const batch = await queryGroup(
              src,
              {
                query: initialQuery,
                keywords: await siteTerms(src),
                filters,
                scope: initialScope,
                ...parsedSelection,
                requestGeneration: current,
              },
              controller.signal,
            );
            if (controller.signal.aborted || current !== generation.current) return;
            accumulatedItems.push(...batch.items);
            accumulatedSources.push(...batch.sources);
            groupBatches.current.set(src, batch);
          } catch (err) {
            if (controller.signal.aborted || current !== generation.current) return;
            const failed = failedSources(err, src);
            accumulatedSources.push(...failed);
            groupBatches.current.set(src, { items: [], sources: failed });
          } finally {
            done++;
            if (!controller.signal.aborted && current === generation.current) {
              setStreamingProgress({ done, total: eligibleMultiSources.length });
              setResults([...accumulatedItems]);
              setSourceResults([...accumulatedSources]);
            }
          }
        }
      };
      void Promise.all(Array.from({ length: Math.min(4, eligibleMultiSources.length) }, () => runWorker())).finally(() => {
        if (!controller.signal.aborted && current === generation.current) {
          saveVisit(searchKey, { items: accumulatedItems, sources: accumulatedSources, groups: groupBatches.current });
          setLoading(false);
          setStreamingProgress(undefined);
        }
      });
      return () => abortRef.current?.abort();
    }

    setLoading(true);
    void api
      .search(
        {
          ...parsedSelection,
          query: initialQuery,
          keywords,
          filters,
          scope: initialScope,
          source: initialSource || undefined,
          cursor: initialCursor || undefined,
          limit: initialLimit,
          requestGeneration: current,
        },
        controller.signal,
      )
      .then((value) => {
        if (!controller.signal.aborted && current === generation.current) {
          const items = value.items ?? [];
          const sources = Array.isArray(value.sources)
            ? (value.sources as SearchStatus[])
            : [];
          saveVisit(searchKey, { items, sources, nextCursor: value.page?.nextCursor });
          setResults(items);
          setNextCursor(value.page?.nextCursor);
          setSourceResults(sources);
        }
      })
      .catch((reason) => {
        if (controller.signal.aborted || current !== generation.current) return;
        if (initialCursor && expiredCursor(reason)) {
          const first = new URLSearchParams(dateParams);
          first.delete('cursor');
          navigate('/search?' + first);
          return;
        }
        const sources = failedSources(reason, initialSource || undefined);
        if (sources.some(verificationIdOf)) {
          saveVisit(searchKey, { items: [], sources });
          setSourceResults(sources);
        } else setError(reason);
      })
      .finally(() => {
        if (!controller.signal.aborted && current === generation.current) setLoading(false);
      });
    return () => abortRef.current?.abort();
  }, [selection, initialQuery, initialKeywords, initialScope, initialSource, initialCursor, initialLimit, initialFilters, awaitingCatalog, emptyScope, execution, check.ready, requestScope]);

  const filtersForQuery = (query: string) => {
    if (query === initialQuery || !parsedFilters || !Array.isArray(manifest?.searchFilters)) return initialFilters;
    return JSON.stringify(resetDependents({...parsedFilters}, manifest.searchFilters));
  };
  const submitUrl = (
    queryValue: string,
    scope = initialScope,
    source = initialSource,
    cursor = '',
    limit = initialLimit,
    nextView: string = override ?? (initialSource ? '' : 'grouped'),
    filters = filtersForQuery(queryValue),
  ) =>
    '/search?q=' +
    encodeURIComponent(queryValue) +
    '&scope=' +
    encodeURIComponent(scope) +
    '&source=' +
    encodeURIComponent(source) +
    (from ? '&from=' + encodeURIComponent(from) : '') + (to ? '&to=' + encodeURIComponent(to) : '') +
    (cursor ? '&cursor=' + encodeURIComponent(cursor) : '') +
    '&limit=' +
    String(limit) +
    (nextView ? '&view=' + encodeURIComponent(nextView) : '') +
    (filters || (source && dateParams.has('filters')) ? '&filters=' + encodeURIComponent(filters) : '') +
    (queryValue === initialQuery && initialKeywords ? '&keywords=' + encodeURIComponent(initialKeywords) : '') +
    searchSelectionQuery(dateParams);

  const groupKeywords = (batch?: SearchBatch) => batch?.keywords && !initialKeywords
    ? '&keywords=' + encodeURIComponent(JSON.stringify(batch.keywords)) : '';

  const repeatSearch = () => {
    searchVisits.delete(visitKey(requestScope) ?? '');
    setExecution(value => value + 1);
  };

  const retrySource = async (source: string, inPlace = false) => {
    if (loading) return;
    // 混合结果的游标绑定整个站点集合。打开独立结果页，返回时复用原集合及位置。
    if (!inPlace && (!fanOut || !previous?.groups)) {
      if (source === initialSource && !initialCursor) repeatSearch();
      else navigate(submitUrl(initialQuery, initialScope, source, '', initialLimit, '')
        + (initialFilters || dateParams.has('filters') ? '' : '&filters='));
      return;
    }
    const key = ensureVisitKey(requestScope);
    const controller = new AbortController();
    abortRef.current = controller;
    setLoading(true);
    setCancelled(false);
    setError(undefined);
    const prior = previous?.groups?.get(source);
    const priorItems = prior?.items ?? loadedResults.filter(work => work.source === source);
    // 与当前弹窗对应的错误仅代表一个关键词，其他关键词的成功和失败都保留。
    const failure = inPlace ? sourceResults.find(row => row.source === source && verificationIdOf(row)) : undefined;
    const retryCursor = (failure?.details as { retryCursor?: string } | undefined)?.retryCursor;
    let batch: SearchBatch;
    try {
      const params = {
        query: initialQuery,
        keywords: prior?.keywords ?? previous?.keywords ?? (initialKeywords ? JSON.parse(initialKeywords) : undefined),
        filters: initialFilters ? JSON.parse(initialFilters) : undefined,
        scope: initialScope,
        ...JSON.parse(selection),
        requestGeneration: generation.current,
      };
      if (previous?.groups) {
        batch = await queryGroup(source, { ...params, cursor: retryCursor || undefined }, controller.signal);
      } else {
        const page = await api.search({
          ...params, source, cursor: retryCursor || (initialSource ? initialCursor || undefined : undefined), limit: initialLimit,
        }, controller.signal);
        batch = { items: page.items, sources: Array.isArray(page.sources) ? page.sources : [], nextCursor: page.page?.nextCursor };
      }
    } catch (error) {
      if (!controller.signal.aborted && expiredCursor(error) && (retryCursor || initialCursor)) {
        setLoading(false);
        if (initialCursor) {
          const first = new URLSearchParams(dateParams);
          first.delete('cursor');
          navigate('/search?' + first);
        } else repeatSearch();
        return;
      }
      // 重试仍失败时保留该站已成功的其他关键词结果及其游标。
      batch = { keywords: prior?.keywords, items: [], nextCursor: prior?.nextCursor ?? previous?.nextCursor, sources: failedSources(error, source) };
      if (retryCursor) {
        for (const row of batch.sources) {
          if (verificationIdOf(row)) row.details = { retryCursor, ...row.details as object };
        }
      }
    }
    if (controller.signal.aborted) return;
    setLoading(false);
    if (visitKey(requestScope) !== key || searchVisits.get(key) !== previous) return;
    const groups = previous?.groups && new Map(previous.groups);
    const mixed = !groups && !initialSource;
    if (mixed || (inPlace && priorItems.length) || batch.sources.some(status => status.status === 'error')) {
      const known = new Set(priorItems.map(item => item.workId));
      const fresh = batch.items.filter(item => !known.has(item.workId));
      batch.items = mixed ? fresh : [...priorItems, ...fresh];
    }
    if (retryCursor) {
      batch.sources = sourceResults.filter(row => row.source === source).flatMap(row => row === failure ? batch.sources : [row]);
    }
    groups?.set(source, batch);
    const items = groups ? [...groups.values()].flatMap(group => group.items)
      : mixed ? [...loadedResults, ...batch.items] : batch.items;
    const sources = [...sourceResults.filter(status => status.source !== source), ...batch.sources];
    // 专用重读返回的下一页仍绑定原混合查询，包含恢复站点的后续页及积压结果。
    const cursor = initialSource ? batch.nextCursor : mixed && retryCursor ? batch.nextCursor ?? previous?.nextCursor : previous?.nextCursor;
    saveVisit(key, { items, sources, groups, nextCursor: cursor });
    if (groups) groupBatches.current = groups;
    setNextCursor(cursor);
    setResults(items);
    setSourceResults(sources);
  };

  const executeOrNavigate = (to: string) => {
    const params = new URL(to, window.location.origin).searchParams;
    if (
      params.get('q') === initialQuery &&
      (params.get('keywords') ?? '') === initialKeywords &&
      params.get('scope') === initialScope &&
      (params.get('source') ?? '') === initialSource &&
      (params.get('cursor') ?? '') === initialCursor &&
      Number(params.get('limit')) === initialLimit &&
      (params.get('view') ?? view) === view &&
      (params.get('filters') ?? '') === initialFilters
    ) {
      repeatSearch();
    } else navigate(to);
  };

  const recent = useLastSearch(shared.incognito === false);
  const clear = () => {
    abortRef.current?.abort();
    setResults([]);
    setSourceResults([]);
    setNextCursor(undefined);
    setError(undefined);
    setLoading(false);
    setCancelled(false);
    if (shared.incognito === false) forgetLastSearch();
    // Dropping just q can launch an unintended filter-only request.
    const next = new URLSearchParams(cleared);
    next.delete('q');
    next.delete('keywords');
    navigate('/search?' + next);
  };

  const restore = () => {
    if (!recent || shared.incognito !== false) return;
    if (recent === location.pathname + location.search) repeatSearch();
    else navigate(recent);
  };

  const siteFilterCount = activeFilterCount(parsedFilters ?? {}, declarations) + Number(!!from) + Number(!!to);
  const filterCount = siteFilterCount + resultFilter.count;
  const cleared = new URLSearchParams(dateParams);
  for (const key of ['cursor', 'from', 'to']) cleared.delete(key);
  // Explicit empty filters keep remembered source defaults from reappearing on this visit.
  cleared.set('filters', '');
  const clearFiltersHref = '/search?' + cleared;
  const scopeHref = (scope: string) => submitUrl(initialQuery, scope);
  const nextHref = nextCursor ? submitUrl(initialQuery, initialScope, initialSource, nextCursor) : undefined;
  const firstHref = submitUrl(initialQuery);

  if (new URLSearchParams(window.location.search).get('mode') === 'reverse') {
    return (
      <>
        <PageHeader title={t('图片反搜')}>
          <a className="navigation-link" href="/search" onClick={(event) => navigateClick(event, navigate, '/search')}>
            {t('搜索')}
          </a>
        </PageHeader>
        <section id="reverse-search">
          <ReverseSearch navigate={navigate} />
        </section>
      </>
    );
  }

  const failures = searchFailures(sourceResults);
  const needsVerification = new Set(sourceResults
    .filter(status => status.status === 'error' && verificationIdOf(status))
    .map(status => status.source));
  const bulkSources = [...failures.keys()].filter(source => !needsVerification.has(source));
  const successfulSites = new Set(sourceResults
    .filter(status => status.status !== 'error' && !failures.has(status.source))
    .map(status => status.source)).size;
  const foldFailures = bulkSources.length > 1 && !!previous?.groups;
  const renderFailure = ([source, errors]: [string, Set<string>]) => (
    <StatusMessage
      key={source}
      tone="warning"
      title={sourceLabel(source) + ' · ' + t('站点查询失败')}
    >
      {[...errors].map(message => <span key={message}>{message}</span>)}
      <a
        href={'/source/' + encodeURIComponent(source)}
        onClick={(event) => navigateClick(event, navigate, '/source/' + encodeURIComponent(source))}
      >
        {t('查看站点')}
      </a>
      <button className="chip" disabled={loading} onClick={() => void retrySource(source)}>
        {t('重新查询')}
      </button>
      <ReadVerification source={source} disabled={loading || cancelled}
        error={sourceResults.find(status => status.source === source && status.status === 'error' && verificationIdOf(status))}
        onRetry={() => void retrySource(source, true)} />
    </StatusMessage>
  );
  const failureCards = [...failures].filter(([source]) => !foldFailures || needsVerification.has(source)).map(renderFailure);
  const hiddenFailures = foldFailures ? [...failures].filter(([source]) => !needsVerification.has(source)).map(renderFailure) : null;
  const retryFailed = async () => {
    if (loading || !previous?.groups) return;
    const key = ensureVisitKey(requestScope);
    const controller = new AbortController();
    abortRef.current = controller;
    setLoading(true);
    setCancelled(false);
    const groups = new Map(previous.groups);
    const queue = bulkSources.slice();
    const worker = async () => {
      while (queue.length && !controller.signal.aborted) {
        const source = queue.shift()!;
        const prior = groups.get(source);
        try {
          const batch = await queryGroup(source, {
            query: initialQuery, scope: initialScope, ...JSON.parse(selection),
            keywords: prior?.keywords ?? (initialKeywords ? JSON.parse(initialKeywords) : undefined),
            filters: initialFilters ? JSON.parse(initialFilters) : undefined,
            requestGeneration: generation.current,
          }, controller.signal);
          const items = prior?.items ?? [];
          const known = new Set(items.map(item => item.workId));
          groups.set(source, { ...batch, items: [...items, ...batch.items.filter(item => !known.has(item.workId))] });
        } catch (error) {
          groups.set(source, { items: [], ...prior, sources: failedSources(error, source) });
        }
      }
    };
    await Promise.all(Array.from({length: Math.min(queue.length, 3)}, worker));
    if (controller.signal.aborted) return;
    setLoading(false);
    if (visitKey(requestScope) !== key || searchVisits.get(key) !== previous) return;
    const items = [...groups.values()].flatMap(group => group.items);
    const sources = [...groups.values()].flatMap(group => group.sources);
    saveVisit(key, { ...previous, items, sources, groups });
    groupBatches.current = groups;
    setResults(items);
    setSourceResults(sources);
  };

  const scopeLabel = (
    <span className="search-scope-label" id={scopeDescriptionId}>
      {t('搜索范围：')}{' '}
      {initialSource ? <bdi>{sourceLabel(initialSource)}</bdi> : awaitingCatalog ? t('正在加载') :
        <>{t('参与搜索的站点')} · <bdi className="search-count">{eligibleMultiSources.length} / {candidates.length}</bdi></>}
      {!initialSource && eligibleMultiSources.length > 0 && eligibleMultiSources.length <= 5 && ' · ' + eligibleMultiSources.map(sourceLabel).join('、')}
      {streamingProgress ? ` · ${t('已完成')} ${streamingProgress.done} / ${streamingProgress.total}` : ''}
    </span>
  );

  return (
    <div className="search-page">
      <PageHeader title={initialSource ? t('站内搜索') : t('搜索')}>
        <SearchBox
          scopeDescriptionId={scopeDescriptionId}
          navigate={navigate}
          initial={initialQuery}
          scope={initialScope}
          source={initialSource}
          view={view}
          suggestionSources={initialSource ? undefined : eligibleMultiSources}
          savedConditions={initialSource ? term => {
            const params = new URLSearchParams({ filters: filtersForQuery(term) });
            if (from) params.set('from', from);
            if (to) params.set('to', to);
            return filterPreset(params, declarations);
          } : undefined}
          onSearch={(queryValue, keywords) => {
            const url = new URL(submitUrl(queryValue), location.origin);
            if (keywords?.length) url.searchParams.set('keywords', JSON.stringify(keywords));
            else url.searchParams.delete('keywords');
            executeOrNavigate(url.pathname + url.search);
          }}
        />
      </PageHeader>

      <div className="search-controls">
        {emptyScope && !candidates.length ? (
          <p role="status" id={scopeDescriptionId}>
            {sourceCatalog.error ? t('操作未完成，请重试。') :
              sourceCatalog.data?.some(site => site.installed !== false) ? t('当前范围没有启用的站点') : t('尚未安装')}{' '}
            <a className="chip" href="/sources" onClick={event => navigateClick(event, navigate, '/sources')}>{t('管理站点')}</a>
          </p>
        ) : awaitingCatalog ? scopeLabel : (
          <SearchScope key={JSON.stringify([initialSource, initialScope, selection, excluded])}
            summary={scopeLabel} navigate={navigate} sources={candidates} excluded={excluded} empty={emptyScope} />
        )}
        {emptyScope && candidates.length > 0 && (
          <p role="status">{t('没有可参与本次聚合搜索的站点，请重新选择范围。')}</p>
        )}

        {(initialSource && manifest) || filterCount || initialFilters ? (
          <div className="search-filter-summary">
            {initialSource && manifest && (
              <details ref={filterPanel} className="browse-tools" data-active={filterCount > 0}
                onToggle={event => { if (event.currentTarget.open) setFilterOpened(true); }}>
                <summary>{t('筛选')}{filterCount > 0 && ' · ' + filterCount}</summary>
                {resultFilter.controls}
                {resultFilter.controls && <h3>{t('站点条件')}</h3>}
                {filterOpened && <SourceSearchForm source={initialSource} manifest={manifest} navigate={navigate} results
                  onApplied={() => { if (filterPanel.current) filterPanel.current.open = false; }}
                  onReapply={check.issue && check.retry} />}
              </details>
            )}
            {(filterCount > 0 || initialFilters) && (
              <button type="button" className="chip" onClick={() => {
                resultFilter.reset();
                if (siteFilterCount || initialFilters) navigate(clearFiltersHref);
              }}>{t('清除全部筛选')}</button>
            )}
          </div>
        ) : null}
        <FilterCheckStatus check={check} label={t('筛选')} edit={() => {
          if (filterPanel.current) {
            filterPanel.current.open = true;
            filterPanel.current.querySelector('summary')?.focus();
          }
        }} />
        <details className="browse-tools search-options">
          <summary>{t('更多')}</summary>
          <details className="browse-tools" id="reverse-search">
            <summary>{t('以图搜图')}</summary>
            <ReverseSearch navigate={navigate} />
          </details>
          <div className="filter-row">
            <button className="chip" type="button" disabled={!recent} onClick={restore}>
              {t('恢复上次搜索')}
            </button>
            {shared.incognito === true ? <span className="filter-label">{t('无痕模式不保存或恢复最近搜索')}</span> : null}
            <button className="chip" type="button" onClick={clear}>
              {t('清空结果')}
            </button>
            {loading ? (
              <button
                className="chip"
                type="button"
                onClick={() => {
                  abortRef.current?.abort();
                  setLoading(false);
                  setStreamingProgress(undefined);
                  setCancelled(true);
                }}
              >
                {t('取消搜索')}
              </button>
            ) : null}
          </div>
          <div className="filter-row" role="group" aria-label={t('范围')}>
            <a
              href={scopeHref('all')}
              className={'chip ' + (initialScope === 'all' ? 'active' : '')}
              onClick={(event) => navigateClick(event, navigate, scopeHref('all'))}
            >
              {t('全部内容')}
            </a>
            <a
              href={scopeHref('title')}
              className={'chip ' + (initialScope === 'title' ? 'active' : '')}
              onClick={(event) => navigateClick(event, navigate, scopeHref('title'))}
            >
              {t('标题')}
            </a>
            {(
              [
                ['summary', t('简介')],
                ['id', t('编号')],
                ['link', t('链接')],
                ['metadata', t('资料')],
              ] as const
            ).map(([scope, label]) => (
              <a
                key={scope}
                className={'chip ' + (initialScope === scope ? 'active' : '')}
                href={scopeHref(scope)}
                onClick={(event) => navigateClick(event, navigate, scopeHref(scope))}
              >
                {label}
              </a>
            ))}
          </div>
        </details>

        {(initialQuery || results.length > 0 || loading) && <div className="filter-row result-layout">
          {!initialSource && <Button aria-pressed={view === 'grouped'} onClick={() => setViewInUrl('grouped')}>
            {t('站点分组')}
          </Button>}
          <Button aria-pressed={view === 'grid'} onClick={() => setViewInUrl('grid')}>
            {t('网格')}
          </Button>
          <Button aria-pressed={view === 'list'} onClick={() => setViewInUrl('list')}>
            {t('列表')}
          </Button>
        </div>}
      </div>

      {locallyEmpty && <p role="status">
        {t('已加载的作品中没有符合条件的结果。')}{' '}
        <button className="chip" type="button" onClick={resultFilter.reset}>{t('清除本组')} · {t('当前结果')}</button>
      </p>}
      {cancelled ? <StatusMessage title={t('搜索已取消')}>{t('可以重新提交当前关键词。')}</StatusMessage> : null}
      {bulkSources.length > 1 && previous?.groups && (
        <div className="action-row">
          <span role="status">{t('已完成')} · <bdi>{successfulSites}</bdi> · {t('站点查询失败')} · <bdi>{failures.size}</bdi></span>
          <button className="chip" disabled={loading} onClick={() => void retryFailed()}>
            {t('重试失败的站点')} · {bulkSources.length}
          </button>
        </div>
      )}
      {failureCards}
      {foldFailures && (
        <details className="settings-panel">
          <summary>{t('查看失败来源')} · {bulkSources.length}</summary>
          {hiddenFailures}
        </details>
      )}

      {error ? (
        <button className="chip" onClick={repeatSearch}>
          {t('重试当前搜索')}
        </button>
      ) : null}

      <StateView
        loading={loading && !results.length}
        error={error}
        empty={check.ready && !emptyScope && !locallyEmpty && !loading && !error && !cancelled && Boolean(initialQuery || initialFilters) && !results.length && !sourceResults.some(row => row.status === 'error')}
        emptyDetail={t('没有匹配结果，可修改关键词或筛选条件后重试。')}
      >
        {view === 'grouped'
          ? [...new Set(results.map((work) => work.source))].map((src) => {
              const groupItems = results.filter((work) => work.source === src);
              const batch = groupBatches.current.get(src);
              const fullSourceHref = submitUrl(initialQuery, initialScope, src, '', batch ? 12 : initialLimit, '', initialFilters)
                + (initialFilters || dateParams.has('filters') ? '' : '&filters=') + groupKeywords(batch);
              return (
                <div className="section-block result-group" key={src}>
                  <ContentShelf
                    local
                    heading
                    action={<a href={fullSourceHref} onClick={event => navigateClick(event, href => {
                      navigate(href);
                      if (batch && location.href === new URL(href, location.origin).href) {
                        saveVisit(ensureVisitKey(cacheScope(src)), batch);
                      }
                    }, fullSourceHref)}>
                      {t('查看此站全部')}
                    </a>}
                    shelf={{ key: src, source: src, title: sourceLabel(src), items: groupItems }}
                    navigate={navigate}
                    renderItem={(work) => <WorkCard work={work} navigate={navigate} />}
                  />
                </div>
              );
            })
          : <WorkGrid items={results} view={view} navigate={navigate} />}
      </StateView>

      <nav className="action-row" aria-label={t('搜索分页')}>
        {view !== 'grouped' && fanOut && [...groupBatches.current].map(([src, batch]) => {
          if (!batch.nextCursor) return null;
          const href = submitUrl(initialQuery, initialScope, src, '', 12, view, initialFilters)
            + (initialFilters || dateParams.has('filters') ? '' : '&filters=') + groupKeywords(batch);
          return <a key={src} className="chip" href={href} onClick={event => navigateClick(event, url => {
            navigate(url);
            if (location.href === new URL(url, location.origin).href) saveVisit(ensureVisitKey(cacheScope(src)), batch);
          }, href)}>{sourceLabel(src)} · {t('查看此站全部')}</a>;
        })}
        {initialCursor ? (
          <a className="chip" href={firstHref} onClick={(event) => navigateClick(event, navigate, firstHref)}>
            {t('返回首页')}
          </a>
        ) : null}
        {!loading && !cancelled && !error && nextHref ? (
          <a className="chip" href={nextHref} onClick={(event) => navigateClick(event, navigate, nextHref)}>
            {t('下一页')}
          </a>
        ) : null}
      </nav>
    </div>
  );
}
