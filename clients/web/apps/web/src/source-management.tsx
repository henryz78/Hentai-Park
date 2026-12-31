import { uuid } from './uuid.js';
import { useEffect, useState } from 'react';
import { AdaptiveSheet, confirmAction } from '@hentai-park/design-system';
import type { SiteAccount } from './shared/source-account-sheet.js';
import { request, type Source } from './api.js';
import { categoryLabels, domainOrder } from './browse-ui.js';
import { useBackDismissable } from './native.js';
import { SelectionExit, useSelectionEscape } from './shared/shelf-tools.js';
import { pluginText, t } from './i18n.js';
import { SourceLoginControls } from './source-login-controls.js';

type Row = Record<string, unknown>;
type Setting = {
  key: string;
  label: string;
  description?: string;
  type: string;
  values?: Array<{ value: string | number | boolean; label: string }>;
  options?: Array<{ value: string | number | boolean; label: string }>;
};

const failure = (error: unknown) => (error instanceof Error ? error.message : t('操作未能完成。'));

export function canUninstall(item: Source) {
  return item.installed !== false && item.custom === true && /^[a-f0-9]{64}$/.test(item.installedSha256 ?? '');
}

// Reorder against the full installed catalogue, even when the selection is filtered.
// Keep saved IDs for temporarily unavailable sites without counting them as movable rows.
export function sourceMoves(installed: Source[], selected: Source[], saved: unknown) {
  if (!selected.length) return { first: undefined, last: undefined };
  const order = new Set<string>(Array.isArray(saved) ? saved.filter(id => typeof id === 'string') : []);
  const available = new Set([...installed].sort((a, b) => (a.defaultOrder ?? Number.MAX_SAFE_INTEGER) - (b.defaultOrder ?? Number.MAX_SAFE_INTEGER))
    .map(item => item.source));
  available.forEach(id => order.add(id));
  const picked = new Set(selected.map(item => item.source));
  const current = [...order].filter(id => available.has(id));
  const moved = current.filter(id => picked.has(id));
  const rest = [...order].filter(id => !picked.has(id));
  return {
    first: moved.some((id, index) => current[index] !== id) ? [...moved, ...rest] : undefined,
    last: moved.some((id, index) => current[current.length - moved.length + index] !== id) ? [...rest, ...moved] : undefined,
  };
}

export function SourceSelectionBar({ visible, selected, grouping, moves, busy, cancel, choose, organize, change, onReview, message }: {
  visible: Source[];
  selected: Source[];
  grouping?: Record<string, string>;
  moves: ReturnType<typeof sourceMoves>;
  busy: boolean;
  cancel: () => void;
  choose: (sources: string[]) => void;
  organize: (action: 'first' | 'last' | 'category', domain?: string) => void;
  change: (action: boolean | 'uninstall') => void;
  onReview: () => void;
  message: string;
}) {
  const [more, setMore] = useState(false);
  const [domain, setDomain] = useState('');
  const count = selected.length;
  const complete = count > 0 && count === visible.length;
  const enabled = selected.filter(item => item.enabled).length;
  const removable = selected.filter(canUninstall).length;
  const changed = selected.filter(item => (grouping?.[item.source] ?? '') !== domain).length;
  const open = more && count > 0;
  const summary = t('已选 {count}', { count });
  useEffect(() => { if (!count) setMore(false); }, [count]);
  useBackDismissable(open, () => setMore(false));
  useSelectionEscape(!busy && !open, cancel);

  return <>
    <div className="selection-toolbar source-selection" role="group" aria-label={t('批量操作')} aria-busy={busy}
      onClickCapture={event => {
        // Touch on WebKit does not focus the button opening a sheet.
        if (event.target instanceof HTMLButtonElement) event.target.focus({ preventScroll: true });
      }}>
      <label className="select-visible-sources">
        <input type="checkbox" autoFocus checked={complete} disabled={busy || !visible.length}
          ref={node => { if (node) node.indeterminate = count > 0 && !complete; }}
          onChange={() => choose(complete ? [] : visible.map(item => item.source))} />
        <span>
          <strong aria-live="polite">{summary} / {visible.length}</strong>
          <span>{t(complete ? '取消全选' : '全选')}</span>
        </span>
      </label>
      <SelectionExit busy={busy} cancel={cancel} />
      <div className="source-selection-actions">
        {enabled < count && <button type="button" className="chip" disabled={busy}
          onClick={() => change(true)}>{t('启用站点')} · {count - enabled}</button>}
        {enabled > 0 && <button type="button" className="chip" disabled={busy}
          onClick={() => change(false)}>{t('停用站点')} · {enabled}</button>}
        <button type="button" className="chip" disabled={busy || !count} aria-haspopup="dialog"
          onClick={() => { onReview(); setDomain(''); setMore(true); }}>{t('更多')}</button>
      </div>
    </div>
    <AdaptiveSheet open={open} side="right" title={t('批量操作') + ' · ' + summary} onClose={() => setMore(false)}>
      <div className="source-batch-options">
        {message && <p role="status">{message}</p>}
        <details>
          <summary>{t('排序')}</summary>
          <button type="button" className="plain-tool" disabled={busy || !moves.first} onClick={() => organize('first')}>{t('置顶')}</button>
          <button type="button" className="plain-tool" disabled={busy || !moves.last} onClick={() => organize('last')}>{t('置底')}</button>
        </details>
        <div className="action-row">
          <label className="reader-control-group">{t('站点分区')}
            <select value={domain} disabled={busy} onChange={event => setDomain(event.target.value)}>
              <option value="">{t('来源默认')}</option>
              {domainOrder.map(id => <option key={id} value={id}>{t(categoryLabels[id] ?? id)}</option>)}
            </select>
          </label>
          <button type="button" className="chip" disabled={busy || !changed}
            onClick={() => organize('category', domain)}>{t('应用')} · {changed}</button>
        </div>
        {removable > 0 && <button type="button" className="chip danger-action" disabled={busy}
          onClick={event => {
            event.currentTarget.focus({ preventScroll: true });
            change('uninstall');
          }}>{t('卸载')} · {removable}</button>}
      </div>
    </AdaptiveSheet>
  </>;
}

export function SourceManagement({
  source,
  manifest,
  enabled,
  onOpenAccount,
  account,
  managedVersion,
}: {
  source: string;
  manifest: Row;
  enabled: boolean;
  onOpenAccount?: () => void;
  account: SiteAccount;
  managedVersion: number;
}) {
  const path = '/api/v1/sources/' + encodeURIComponent(source);
  const declarations = (Array.isArray(manifest.settings) ? (manifest.settings as Setting[]) : []).filter(
    (item) => !((manifest.account as Row | undefined)?.managedAccount === true && item.key === 'managedAccount'),
  );
  const [saved, setSaved] = useState<Row>({});
  const [draft, setDraft] = useState<Row>({});
  const settings = { ...saved, ...draft };
  const dirty = Object.keys(draft).length > 0;
  const [hasRequestHeaders, setHasRequestHeaders] = useState(false);
  const [version, setVersion] = useState(0);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [reload, setReload] = useState(0);
  const [loading, setLoading] = useState(true);
  const hasSettings = declarations.length > 0;

  // A managed-account change also advances the settings version. Keep edited fields over the new snapshot.
  useEffect(() => {
    if (!hasSettings) return;
    const abort = new AbortController();
    setLoading(true);
    void request<{ settings: Row; version: number; hasRequestHeaders: boolean }>(path + '/settings', { signal: abort.signal })
      .then(result => {
        if (abort.signal.aborted) return;
        setHasRequestHeaders(result.hasRequestHeaders);
        setSaved(result.settings);
        setVersion(result.version);
      })
      .catch(error => { if (!abort.signal.aborted) setNotice(failure(error)); })
      .finally(() => { if (!abort.signal.aborted) setLoading(false); });
    return () => abort.abort();
  }, [path, hasSettings, managedVersion, reload]);

  const save = async () => {
    setBusy(true);
    setNotice('');
    try {
      const result = await request<{ settings: Row; version: number; hasRequestHeaders: boolean }>(path + '/settings', {
        method: 'PATCH',
        body: JSON.stringify({ settings, version, requestKey: uuid() }),
      });
      setSaved(result.settings);
      setHasRequestHeaders(result.hasRequestHeaders);
      setVersion(result.version);
      setDraft({});
      setNotice(t('站点设置已保存。'));
    } catch (error) {
      setNotice(failure(error) + t(' 当前草稿已保留，可重新读取后再保存。'));
    } finally {
      setBusy(false);
    }
  };

  // Disabled installed sources keep local settings editable, but must not run account or verification flows.

  return (
    <>
      {enabled ? <SourceLoginControls
        source={source}
        verification
        onCompleted={() => setNotice(t('站点验证已完成，请返回内容页面重试。'))}
      /> : null}
      {enabled && manifest.account && onOpenAccount ? (
        <section className="settings-panel source-account-summary-row" aria-label={t('站点账号状态')}>
          <div>
            <h2 style={{ margin: 0 }}>{t('账号状态')}</h2>
            <p role="status" style={{ margin: '4px 0 0' }}>
              {account.label}
            </p>
          </div>
          <button
            type="button"
            className={account.loggedIn ? 'secondary-link' : 'primary-link'}
            onClick={onOpenAccount}
          >
            {account.loggedIn ? t('管理账号') : t('站点登录')}
          </button>
        </section>
      ) : null}

      {declarations.length ? (
        <section className="settings-panel" aria-label={t('站点设置')}>
          <h2>{t('站点设置')}</h2>
          <form
            inert={busy || loading}
            onSubmit={(event) => {
              event.preventDefault();
              void save();
            }}
          >
            {declarations.map((item) => {
              const options = item.values ?? item.options ?? [];
              const value = settings[item.key];
              const change = (next: unknown) => {
                setDraft(current => ({ ...current, [item.key]: next }));
              };
              if (item.type === 'multi') {
                const selectedArr = Array.isArray(value) ? value.map((v) => JSON.stringify(v)) : [];
                return (
                  <fieldset key={item.key}>
                    <legend>{pluginText(manifest, item.label)}</legend>
                    <div className="multi-pill-group">
                      {options.map((opt) => {
                        const ser = JSON.stringify(opt.value);
                        const active = selectedArr.includes(ser);
                        return (
                          <button
                            key={ser}
                            type="button"
                            className={`chip ${active ? 'active' : ''}`}
                            aria-pressed={active}
                            onClick={() => {
                              const nextArr = active ? selectedArr.filter((s) => s !== ser) : [...selectedArr, ser];
                              change(
                                nextArr
                                  .map((s) => options.find((c) => JSON.stringify(c.value) === s)?.value)
                                  .filter((v) => v !== undefined),
                              );
                            }}
                          >
                            {pluginText(manifest, opt.label)}
                          </button>
                        );
                      })}
                    </div>
                  </fieldset>
                );
              }
              return (
                <label key={item.key}>
                  {pluginText(manifest, item.label)}
                  {item.type === 'switch' ? (
                    <input
                      type="checkbox"
                      role="switch"
                      checked={value === true}
                      onChange={(event) => change(event.target.checked)}
                    />
                  ) : item.type === 'select' ? (
                    <select
                      value={value === undefined ? '' : JSON.stringify(value)}
                      onChange={(event) =>
                        change(options.find((option) => JSON.stringify(option.value) === event.target.value)?.value)
                      }
                    >
                      <option value="" disabled>
                        {t('请选择')}
                      </option>
                      {options.map((option) => (
                        <option key={JSON.stringify(option.value)} value={JSON.stringify(option.value)}>
                          {pluginText(manifest, option.label)}
                        </option>
                      ))}
                    </select>
                  ) : (
                    <input
                      type={item.type === 'number' ? 'number' : item.type === 'password' ? 'password' : 'text'}
                      value={typeof value === 'string' || typeof value === 'number' ? value : ''}
                      placeholder={item.key === 'siteRequestHeaders' && hasRequestHeaders && value === undefined ? '••••••••' : undefined}
                      autoComplete="off"
                      onChange={(event) =>
                        change(item.type === 'number' ? Number(event.target.value) : event.target.value)
                      }
                    />
                  )}
                  {item.key === 'siteRequestHeaders' && hasRequestHeaders && value === undefined ? (
                    <button type="button" className="chip" onClick={() => change('')}>{t('清除')}</button>
                  ) : null}
                  <small>{item.description ? pluginText(manifest, item.description) : null}</small>
                </label>
              );
            })}
            <div className="action-row">
              <button className="primary-link" disabled={busy || !dirty}>
                {t('保存站点设置')}
              </button>
              <button
                className="chip"
                type="button"
                disabled={busy}
                onClick={async () => {
                  if (!dirty || (await confirmAction(t('重新读取将丢弃此标签页尚未保存的站点设置，继续？')))) {
                    setDraft({});
                    setNotice('');
                    setReload(value => value + 1);
                  }
                }}
              >
                {t('重新读取')}
              </button>
            </div>
          </form>
        </section>
      ) : null}

      {notice ? <p role="status">{notice}</p> : null}
    </>
  );
}
