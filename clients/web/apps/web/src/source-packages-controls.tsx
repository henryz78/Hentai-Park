import { uuid } from './uuid.js';
import { t, pluginText } from './i18n.js';
import { categoryLabels } from './browse-ui.js';
import { useEffect, useRef, useState } from 'react';
import { useSiteFilters } from './site-filters.js';
import { request, type Source } from './api.js';
import { officialRepositories } from '@hentai-park/domain-model';
type Entry = {
  key: string;
  name: string;
  version: string;
  url: string;
  sha256: string;
  apiVersion: number;
  minAppVersion: string;
  category?: string;
  type?: string;
  description?: string;
  reverseSearchOnly?: boolean;
  metadataOnly?: boolean;
  repositoryUrl?: string;
  official?: boolean;
};
type Preview = {
  candidateId: string;
  source: string;
  manifest: Record<string, unknown>;
  version: string;
  sha256: string;
  url: string;
  expiresAt: number;
  currentVersion: string | null;
  currentSha256: string | null;
  permissions: { added: string[]; removed: string[] };
  official: boolean;
};
const typeLabels: Record<string, string> = {
  video: '视频',
  comic: '漫画',
  novel: '小说',
  voice: '音频',
  game: '游戏',
  tavern: '酒馆',
  article: '文章',
};
const message = (error: unknown) => (error instanceof Error ? error.message : t('操作未完成，请重试。'));
const defaultRepositories = officialRepositories.channels.map(
  (channel) => officialRepositories.base + '/' + channel + '/index.json',
);
export function SourcePackageControls({
  installed,
  onInstalled,
}: {
  installed: Source[] | undefined;
  onInstalled?: () => void;
}) {
  const [url, setUrl] = useState(''),
    [digest, setDigest] = useState(''),
    [repository, setRepository] = useState(defaultRepositories[0]),
    [official, setOfficial] = useState(true),
    [entries, setEntries] = useState<Entry[]>([]),
    [failures, setFailures] = useState<Record<string, string>>({}),
    [preview, setPreview] = useState<Preview>(),
    [confirmed, setConfirmed] = useState(false),
    [busy, setBusy] = useState(false),
    [notice, setNotice] = useState('');
  const generation = useRef(0),
    previewPanel = useRef<HTMLDivElement>(null),
    previewTrigger = useRef<HTMLElement | null>(null);
  const [selection, setSelection] = useState<string[]>([]);
  const [queue, setQueue] = useState<Entry[]>([]);
  const [completed, setCompleted] = useState<string[]>([]);
  const [updates, setUpdates] = useState(false);
  const existing = new Map(installed?.map((site) => [site.source, site]));
  const done = new Set(completed);
  const selected = new Set(selection);
  const isNew = (entry: Entry) => !existing.has(entry.key) && !done.has(entry.key);
  const selectable = (entry: Entry) => isNew(entry) || entry.official || existing.get(entry.key)?.custom;
  const available = entries.filter(isNew);
  const all = available.length > 0 && available.every((entry) => selected.has(entry.key));
  const locked = busy || !!preview;
  const filters = useSiteFilters(
    entries,
    (entry) => entry.category || 'other',
    (entry) => [entry.name, entry.key, entry.description],
    locked,
  );
  const results = filters.visible.filter(isNew);
  useEffect(() => {
    if (preview) {
      previewPanel.current?.focus();
      previewPanel.current?.scrollIntoView({ block: 'nearest' });
    }
  }, [preview]);
  const post = <T,>(path: string, body: unknown) =>
    request<T>('/api/v1/source-packages/' + path, { method: 'POST', body: JSON.stringify(body) });
  const run = async (action: () => Promise<void>) => {
    if (busy) return;
    setBusy(true);
    setNotice('');
    try {
      await action();
    } catch (error) {
      setNotice(message(error));
    } finally {
      setBusy(false);
    }
  };
  const inspect = async (action: () => Promise<Preview>) => {
    previewTrigger.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const current = ++generation.current;
    setPreview(undefined);
    setConfirmed(false);
    await run(async () => {
      const value = await action();
      if (current === generation.current) {
        setPreview(value);
        setNotice(t('已验证脚本校验值，请核对插件身份与权限后安装。'));
      }
    });
  };
  const closeRepository = () => {
    filters.reset();
    setEntries([]);
    setQueue([]);
    setSelection([]);
    setFailures({});
    setNotice('');
  };
  const loadRepository = () =>
    run(async () => {
      if (!installed) return;
      const result = await post<{ entries: Entry[]; failures: Record<string, string> }>('repository', {
        url: repository,
        official,
      });
      filters.reset();
      setUpdates(false);
      setCompleted([]);
      setSelection(result.entries.filter((entry) => !existing.has(entry.key)).map((entry) => entry.key));
      setQueue([]);
      setEntries(result.entries.map((entry) => ({ ...entry, repositoryUrl: repository, official })));
      setFailures(result.failures);
      setPreview(undefined);
      setConfirmed(false);
      setNotice(result.entries.length ? '' : t('此索引没有可安装的插件。'));
    });
  const check = () =>
    run(async () => {
      const result = await post<{
        complete: boolean;
        failures: Record<string, string>;
        updates: Array<{ entry: Entry; currentVersion: string }>;
        withdrawn: Array<{ source: string; version: string }>;
      }>('check', {});
      filters.reset();
      setUpdates(true);
      setCompleted([]);
      setQueue([]);
      setSelection([]);
      setEntries(
        result.updates.map((value) => ({
          ...value.entry,
          official: true,
          repositoryUrl: defaultRepositories[value.entry.reverseSearchOnly ? 1 : value.entry.metadataOnly ? 2 : 0],
        })),
      );
      setFailures(result.failures);
      setPreview(undefined);
      setConfirmed(false);
      setNotice(
        (result.complete ? t('三个官方频道检查完成。') : t('部分频道不可用，未推断插件撤回。')) +
          t(' 发现 ') +
          result.updates.length +
          t(' 项更新。') +
          (result.withdrawn.length
            ? t(' 官方已撤回：') +
              result.withdrawn.map((value) => value.source).join('、') +
              t('；当前安装保留，请手动处理。')
            : ''),
      );
    });
  const openedUpdates = useRef(false);
  useEffect(() => {
    if (!installed || openedUpdates.current || new URLSearchParams(location.search).get('updates') !== '1') return;
    openedUpdates.current = true;
    document.getElementById('source-package-heading')?.scrollIntoView();
    void check();
  }, [installed]);
  const fetchEntry = (entry: Entry) =>
    post<Preview>('repository-preview', {
      url: entry.repositoryUrl,
      key: entry.key,
      official: entry.official === true,
    });
  const start = (items: Entry[]) => {
    if (!items.length) return;
    setQueue(items);
    void inspect(() => fetchEntry(items[0]!));
  };
  const install = () =>
    run(async () => {
      if (!preview || !confirmed) return;
      await post('install', {
        source: preview.source,
        candidateId: preview.candidateId,
        expectedSha256: preview.sha256,
        expectedVersion: preview.version,
        expectedCurrentVersion: preview.currentVersion,
        expectedCurrentSha256: preview.currentSha256,
        confirmed: true,
        requestKey: uuid(),
      });
      setPreview(undefined);
      setConfirmed(false);
      setNotice(t('插件已安装，原版本可通过插件更新操作回滚。'));
      onInstalled?.();
      const remaining = queue.slice(1);
      setQueue(remaining);
      setCompleted((previous) => [...previous, preview.source]);
      setSelection((previous) => previous.filter((key) => key !== preview.source));
      if (remaining.length) {
        const next = await fetchEntry(remaining[0]!);
        setPreview(next);
        setNotice(t('已验证脚本校验值，请核对插件身份与权限后安装。'));
      }
    });
  const label = (labels: Record<string, string>, value?: string) =>
    value && Object.prototype.hasOwnProperty.call(labels, value) ? t(labels[value]!) : value;
  return (
    <section className="settings-panel" aria-labelledby="source-package-heading">
      <h2 id="source-package-heading">{t('安装与更新插件')}</h2>

      <div className="source-repository">
        <form
          onSubmit={(event) => {
            event.preventDefault();
            void loadRepository();
          }}
        >
          <label>
            {t('站点')}
            <select
              value={defaultRepositories.includes(repository!) ? repository : 'custom'}
              disabled={locked}
              onChange={(event) => {
                if (event.target.value !== 'custom') {
                  closeRepository();
                  setRepository(event.target.value);
                  setOfficial(true);
                }
              }}
            >
              {defaultRepositories.map((value, index) => (
                <option key={value} value={value}>
                  {t(['作品', '图片反搜', '资料'][index]!)}
                </option>
              ))}
              {!defaultRepositories.includes(repository!) ? (
                <option value="custom">{t('仓库索引 HTTPS 地址')}</option>
              ) : null}
            </select>
          </label>
          <details className="advanced-options">
            <summary>{t('仓库索引 HTTPS 地址')}</summary>
            <label>
              {t('仓库索引 HTTPS 地址')}
              <input
                type="url"
                value={repository}
                required
                onChange={(event) => {
                  closeRepository();
                  setRepository(event.target.value);
                  setOfficial(defaultRepositories.includes(event.target.value));
                }}
                disabled={locked}
              />
            </label>
            <label>
              <input
                type="checkbox"
                checked={official}
                onChange={(event) => {
                  closeRepository();
                  setOfficial(event.target.checked);
                }}
                disabled={locked}
              />
              {t('官方索引，校验固定提交与分发频道')}
            </label>
          </details>
          <div className="action-row">
            <button className="primary-link" disabled={locked || !installed}>
              {t('加载仓库')}
            </button>
            <button className="chip" type="button" disabled={locked} onClick={() => void check()}>
              {t('检查三个官方频道更新')}
            </button>
          </div>
        </form>
        {Object.keys(failures).length ? (
          <div role="status">
            <p>{t('以下条目或频道未能验证：')}</p>
            <ul>
              {Object.entries(failures).map(([key, value]) => (
                <li key={key}>
                  {key}：{value}
                </li>
              ))}
            </ul>
          </div>
        ) : null}
        {entries.length > 0 && (
          <>
            {!updates && (
              <>
                <h3>{t('选择要安装的站点')}</h3>
                <p>{t('新站点默认全选，安装后启用。')}</p>
              </>
            )}
            <div className="action-row">
              <button className="chip" disabled={locked} onClick={closeRepository}>
                {t('取消')}
              </button>
            </div>
            {filters.controls}
            {updates && (
              <button type="button" className="chip" disabled={locked || !installed || !filters.visible.some(entry => !done.has(entry.key))}
                onClick={() => start(filters.visible.filter(entry => !done.has(entry.key)))}>
                {t('更新前审阅')} · {filters.visible.filter(entry => !done.has(entry.key)).length}
              </button>
            )}
            {!updates && (
              <div className="action-row">
                <label className="remember-filters">
                  <input
                    type="checkbox"
                    checked={all || (!available.length && !!selection.length)}
                    disabled={locked || !installed || (!available.length && !selection.length)}
                    onChange={(event) =>
                      setSelection(
                        event.target.checked
                          ? [...new Set([...selection, ...available.map((entry) => entry.key)])]
                          : [],
                      )
                    }
                  />
                  {t('全选')}
                </label>
                <span role="status">{t('已选 {count}', { count: selection.length })}</span>
                {filters.active && (
                  <button
                    className="chip"
                    disabled={locked || !installed || !results.length}
                    onClick={() => setSelection(results.map((entry) => entry.key))}
                  >
                    {t('仅选当前结果')}
                  </button>
                )}
                <button
                  className="primary-link"
                  disabled={locked || !selection.length || !installed}
                  onClick={() => start(entries.filter((entry) => selected.has(entry.key) && selectable(entry)))}
                >
                  {t('安装站点')}
                </button>
              </div>
            )}
            <ul className="chapter-list site-candidates">
              {filters.visible.map((entry) => {
                const detail = [
                  !isNew(entry) && t('已安装'),
                  label(categoryLabels, entry.category),
                  'v' + entry.version,
                  label(typeLabels, entry.type),
                ]
                  .filter(Boolean)
                  .join(' · ');
                return (
                  <li key={entry.key}>
                    <label className="site-choice">
                      {!updates && (
                        <input
                          type="checkbox"
                          checked={selected.has(entry.key)}
                          disabled={locked || !installed || !selectable(entry)}
                          onChange={(event) =>
                            setSelection(
                              event.target.checked
                                ? [...selection, entry.key]
                                : selection.filter((key) => key !== entry.key),
                            )
                          }
                        />
                      )}
                      <span>
                        <strong>{entry.name}</strong> · {entry.key}
                        <small className="chapter-state">{detail}</small>
                        {entry.description && <small className="chapter-state">{entry.description}</small>}
                      </span>
                    </label>
                    <button
                      className="chip"
                      disabled={locked || (!updates && (!installed || !selectable(entry)))}
                      onClick={() => start([entry])}
                    >
                      {t('预览 ')}
                      {entry.name}
                    </button>
                  </li>
                );
              })}
            </ul>
          </>
        )}
      </div>
      <details className="advanced-options">
        <summary>{t('校验并预览脚本')}</summary>
        <p>
          {t('输入插件 HTTPS 地址直接预览（可选填写 SHA-256 校验值；留空时由服务端自动计算并在下方展示供人工核对）。')}
        </p>
        <form
          onSubmit={(event) => {
            event.preventDefault();
            setQueue([]);
            void inspect(() => post<Preview>('preview', { url, ...(digest.trim() ? { sha256: digest.trim() } : {}) }));
          }}
        >
          <div className="form-row">
            <label>
              {t('脚本 HTTPS 地址')}
              <input
                type="url"
                required
                value={url}
                onChange={(event) => setUrl(event.target.value)}
                disabled={locked}
                placeholder="https://example.com/source.js"
              />
            </label>
            <label>
              {t('发布者提供的 SHA-256（可选）')}
              <input
                pattern="[a-fA-F0-9]{64}"
                value={digest}
                onChange={(event) => setDigest(event.target.value)}
                disabled={locked}
                autoComplete="off"
                spellCheck={false}
              />
            </label>
          </div>
          <button className="chip" disabled={locked}>
            {t('校验并预览脚本')}
          </button>
        </form>
      </details>
      {preview ? (
        <div ref={previewPanel} tabIndex={-1} role="group" aria-label={t('插件安装预览')}>
          <h3>{pluginText(preview.manifest, String(preview.manifest.name ?? preview.source))}</h3>
          <dl>
            <dt>{t('插件标识')}</dt>
            <dd>{preview.source}</dd>
            <dt>{t('版本')}</dt>
            <dd>
              {preview.currentVersion ?? t('尚未安装')} → {preview.version}
            </dd>
            <dt>SHA-256</dt>
            <dd style={{ overflowWrap: 'anywhere' }}>
              <code>{preview.sha256}</code>
            </dd>
            <dt>{t('脚本地址')}</dt>
            <dd style={{ overflowWrap: 'anywhere' }}>{preview.url}</dd>
          </dl>
          <h4>{t('新增权限')}</h4>
          {preview.permissions.added.length ? (
            <ul>
              {preview.permissions.added.map((value) => (
                <li key={value}>{value}</li>
              ))}
            </ul>
          ) : (
            <p>{t('没有新增权限。')}</p>
          )}
          <h4>{t('移除权限')}</h4>
          {preview.permissions.removed.length ? (
            <ul>
              {preview.permissions.removed.map((value) => (
                <li key={value}>{value}</li>
              ))}
            </ul>
          ) : (
            <p>{t('没有移除权限。')}</p>
          )}
          <p>
            {t('预览有效至 ')}
            {new Date(preview.expiresAt).toLocaleTimeString()}
            {t('。安装状态变化后需要重新预览。')}
          </p>
          <label>
            <input
              type="checkbox"
              checked={confirmed}
              onChange={(event) => setConfirmed(event.target.checked)}
              disabled={busy}
            />
            {t('我已核对插件身份、校验值和权限变化')}
          </label>
          <div className="action-row">
            <button
              className="primary-link"
              disabled={busy || !confirmed || Date.now() >= preview.expiresAt}
              onClick={() => void install()}
            >
              {t('确认安装 ')}
              {preview.version}
            </button>
            <button
              className="chip"
              disabled={busy}
              onClick={() => {
                generation.current++;
                setQueue([]);
                setPreview(undefined);
                setConfirmed(false);
                setNotice('');
                requestAnimationFrame(() => previewTrigger.current?.focus());
              }}
            >
              {t('取消预览')}
            </button>
          </div>
        </div>
      ) : null}
      {notice ? (
        <p role="status" aria-live="polite">
          {notice}
        </p>
      ) : null}
      {busy ? <p role="status">{t('正在处理插件请求…')}</p> : null}
    </section>
  );
}
