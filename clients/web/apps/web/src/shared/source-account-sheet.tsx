import { useState } from 'react';
import { AdaptiveSheet, confirmAction, showToast } from '@hentai-park/design-system';
import { api, request } from '../api.js';
import { pluginText, t } from '../i18n.js';
import { errorMessage, useAsync } from '../page-ui.js';
import { SourceLoginControls } from '../source-login-controls.js';
import { uuid } from '../uuid.js';

type Row = Record<string, unknown>;

type AccountSpec = {
  type?: string;
  loginUrl?: string;
  registerUrl?: string;
  managedAccount?: boolean;
  fields?: Array<{ key: string; label: string; hint?: string; secret?: boolean; optional?: boolean }>;
};

/** Parses pasted Cookie strings (`k=v; k2=v2`), `Cookie:` HTTP headers, Netscape cookies, or JSON into a clean Record. */
export function parsePastedCredentials(raw: string, domains: readonly string[] = []): Record<string, string> | null {
  const trimmed = raw.trim();
  if (!trimmed) return null;
  const accepts = (domain: unknown) => {
    if (typeof domain !== 'string') return false;
    const host = domain.toLowerCase().replace(/^\./, '');
    return Boolean(host) && domains.some(value => value.toLowerCase() === host);
  };
  try {
    const parsed = JSON.parse(trimmed);
    if (Array.isArray(parsed)) {
      const out: Record<string, string> = Object.create(null);
      for (const item of parsed) {
        if (item && typeof item === 'object' && typeof item.name === 'string' && typeof item.value === 'string') {
          if (item.domain === undefined || accepts(item.domain)) out[item.name] = item.value;
        }
      }
      return Object.keys(out).length ? out : null;
    } else if (parsed && typeof parsed === 'object') {
      const out: Record<string, string> = Object.create(null);
      if (typeof parsed.name === 'string' && typeof parsed.value === 'string' && 'domain' in parsed) {
        if (!accepts(parsed.domain)) return null;
        out[parsed.name] = parsed.value;
        return out;
      }
      for (const [k, v] of Object.entries(parsed)) {
        if (typeof v === 'string' || typeof v === 'number') out[k] = String(v);
      }
      return Object.keys(out).length ? out : null;
    }
    return null;
  } catch {
    /* Not JSON — try Netscape or header format */
  }
  const lines = trimmed.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
  if (lines.some((l) => l.split('\t').length >= 7)) {
    const out: Record<string, string> = Object.create(null);
    for (const line of lines) {
      if (line.startsWith('#') && !line.startsWith('#HttpOnly_')) continue;
      const cols = line.replace(/^#HttpOnly_/, '').split('\t');
      if (cols.length >= 7 && cols[5] && accepts(cols[0])) out[cols[5]] = cols[6] ?? '';
    }
    return Object.keys(out).length ? out : null;
  }
  if (lines.length !== 1 || /^[\[{]/.test(trimmed)) return null;
  const cleaned = trimmed.replace(/^cookie\s*:\s*/i, '');
  const out: Record<string, string> = Object.create(null);
  for (const part of cleaned.split(';')) {
    const eq = part.indexOf('=');
    if (eq <= 0) continue;
    const k = part.slice(0, eq).trim();
    const v = part.slice(eq + 1).trim();
    if (k) out[k] = v;
  }
  return Object.keys(out).length ? out : null;
}

export function useSiteAccount(source: string, enabled: boolean, version: number) {
  const state = useAsync(async signal => {
    if (!enabled) return;
    const result = await request<{ account: Row }>('/api/v1/sources/' + encodeURIComponent(source) + '/account', { signal });
    if (!result.account || typeof result.account !== 'object') throw new Error(t('站点查询失败'));
    return result.account;
  }, [source, enabled, version]);
  const value = state.error || state.refreshing ? undefined : state.data;
  const loggedIn = value?.loggedIn === true;
  const configured = value?.configured === true;
  const status = state.error ? t('站点查询失败') : !value ? t('正在读取账号状态')
    : loggedIn ? t('已登录') : configured && value.verified === false ? t('Cookie已保存，账号状态尚未验证') : t('未登录');
  const name = typeof value?.name === 'string' ? value.name.trim() : '';
  return { loggedIn, configured, label: name ? status + ' · ' + name : status, loading: state.loading };
}

export type SiteAccount = ReturnType<typeof useSiteAccount>;

export function SourceAccountSheet({ source, manifest, account, onClose, onRefresh, onUpdated }: {
  source: string;
  manifest: Row;
  account: SiteAccount;
  onClose: () => void;
  onRefresh: () => void;
  onUpdated: (managed: boolean) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [credentials, setCredentials] = useState<Record<string, string>>({});
  const [cookieDraft, setCookieDraft] = useState('');
  const [revision, setRevision] = useState(0);
  const path = '/api/v1/sources/' + encodeURIComponent(source);
  const siteName = pluginText(manifest, String(manifest.name ?? source));
  const accountSpec = manifest.account as AccountSpec;
  const domains = Array.isArray(manifest.domains) ? manifest.domains.filter((d): d is string => typeof d === 'string') : [];
  const managed = useAsync(async signal => {
    if (!accountSpec.managedAccount) return false;
    const result = await request<{ settings: Row }>(path + '/settings', { signal });
    return result.settings.managedAccount === true;
  }, [path, accountSpec.managedAccount, revision]);
  const managedEnabled = managed.data === true;

  const runAccountOp = async (action: 'logout' | 'managed', enableFlag = true) => {
    setBusy(true);
    setNotice('');
    try {
      await request(path + '/' + action, {
        method: 'POST',
        body: JSON.stringify({
          ...(action === 'managed' ? { confirmed: enableFlag, enabled: enableFlag } : {}),
          requestKey: uuid(),
        }),
      });
      setCredentials({});
      setCookieDraft('');
      showToast(t('账号状态已更新。'), 'success');
    } catch (err) {
      setNotice(errorMessage(err));
    } finally {
      if (action === 'managed') setRevision(v => v + 1);
      onUpdated(action === 'managed');
      setBusy(false);
    }
  };

  const submitManualLogin = async () => {
    if (busy) return;
    let payload: Record<string, string>;
    if (accountSpec.type === 'cookies') {
      const parsed = parsePastedCredentials(cookieDraft, domains);
      if (
        !parsed ||
        Object.keys(parsed).length < 1 ||
        Object.keys(parsed).length > 100 ||
        Object.values(parsed).some((value) => typeof value !== 'string')
      ) {
        setNotice(t('未识别到有效 Cookie，支持粘贴 JSON、Cookie 请求头或 Netscape 格式。'));
        return;
      }
      payload = parsed;
    } else {
      payload = credentials;
    }
    setBusy(true);
    setNotice(t('正在提交…'));
    try {
      const res = await api.sourceAction(source, 'login', { credentials: payload });
      if (res.status !== 'completed') throw new Error(t('服务端未确认操作完成'));
      setCredentials({});
      setCookieDraft('');
      setNotice('');
      onUpdated(false);
      showToast(t('登录凭据已保存'), 'success');
    } catch (err) {
      setNotice(errorMessage(err));
    } finally {
      setBusy(false);
    }
  };

  const pasteFromClipboard = async () => {
    try {
      const clip = await navigator.clipboard.readText();
      const fields = accountSpec.fields ?? [];
      if (accountSpec.type === 'session' && fields.length === 1) {
        setCredentials({ [fields[0]!.key]: clip });
        setNotice('');
        return;
      }
      const parsed = parsePastedCredentials(clip, domains);
      if (!parsed) {
        setNotice(t('剪贴板中未识别到 Cookie 或键值凭据。'));
        return;
      }
      if (accountSpec.type === 'cookies') {
        setCookieDraft(JSON.stringify(parsed, null, 2));
      } else {
        const values = Object.fromEntries(fields.filter(f => Object.hasOwn(parsed, f.key)).map(f => [f.key, parsed[f.key]!]));
        if (!Object.keys(values).length) return setNotice(t('剪贴板中未识别到 Cookie 或键值凭据。'));
        setCredentials(prev => ({ ...prev, ...values }));
      }
      setNotice('');
      showToast(t('已从剪贴板解析凭据'), 'success');
    } catch {
      setNotice(t('浏览器拒绝读取剪贴板，请直接在输入框内粘贴。'));
    }
  };

  const hasWebLogin = typeof accountSpec.loginUrl === 'string' && accountSpec.loginUrl.length > 0;
  const hasManualForm = accountSpec.type === 'cookies' || (accountSpec.fields?.length ?? 0) > 0;

  const manualFormBody = hasManualForm ? (
    <form
      className="account-sheet-form"
      inert={busy}
      onSubmit={(e) => {
        e.preventDefault();
        void submitManualLogin();
      }}
    >
      <div className="account-sheet-manual-head">
        <p className="muted">{t('登录信息会经本实例发送给原站，登录会话会保存在本实例。')}</p>
        <button type="button" className="chip" disabled={busy} onClick={() => void pasteFromClipboard()}>
          {t('从剪贴板解析')}
        </button>
      </div>
      {accountSpec.type === 'cookies' ? (
        <label>
          <span>{t('Cookie 凭据')}</span>
          <textarea
            aria-label={t('站点Cookie JSON')}
            value={cookieDraft}
            onChange={(e) => setCookieDraft(e.target.value)}
            autoComplete="off"
            spellCheck={false}
            rows={4}
            required
          />
          <small className="muted">
            {t('支持直接粘贴浏览器 Cookie 字符串、JSON 或 Netscape 格式。登录成功后自动清空输入。')}
          </small>
        </label>
      ) : (
        accountSpec.fields?.map((field) => (
          <label key={field.key}>
            <span>{pluginText(manifest, field.label)}</span>
            <input
              type={field.secret ? 'password' : 'text'}
              value={credentials[field.key] ?? ''}
              onChange={(e) => setCredentials({ ...credentials, [field.key]: e.target.value })}
              autoComplete="off"
              required={!field.optional}
              placeholder={field.hint ? pluginText(manifest, field.hint) : undefined}
            />
          </label>
        ))
      )}
      <div className="action-row" style={{ margin: 0 }}>
        <button className="primary-link" disabled={busy} type="submit">
          {t('登录站点')}
        </button>
      </div>
    </form>
  ) : null;

  return (
    <AdaptiveSheet
      open
      title={`${siteName} · ${t('站点登录')}`}
      closeLabel={t('关闭')}
      onClose={onClose}
    >
      <div className="account-sheet-body">
        <div className="account-sheet-status-row">
          <p role="status" style={{ margin: 0 }}>
            <strong>{account.label}</strong>
          </p>
        </div>

        <div className="account-sheet-actions">
          {hasWebLogin ? (
            <SourceLoginControls
              source={source}
              disabled={busy}
              onCompleted={() => onUpdated(false)}
            />
          ) : null}
          <button
            type="button"
            className="chip"
            disabled={busy || account.loading}
            onClick={() => { setNotice(''); setRevision(v => v + 1); onRefresh(); }}
          >
            {t('刷新账号状态')}
          </button>
          {typeof accountSpec.registerUrl === 'string' ? (
            <a className="chip" href={accountSpec.registerUrl} target="_blank" rel="noreferrer">
              {t('前往原站注册自己的账号')}
            </a>
          ) : null}
          {managed.error ? <span role="status">{t('站点查询失败')}</span> : null}
          {accountSpec.managedAccount === true && managed.data !== undefined && !managed.error ? (
            <button
              type="button"
              className="chip"
              disabled={busy}
              onClick={async () => {
                if (
                  await confirmAction(
                    t('确认向原站注册专用账号？凭据保存在本实例并用于自动重新登录；失败重试复用同一账号，已有手动账号不会被替换。'),
                  )
                ) {
                  void runAccountOp('managed', true);
                }
              }}
            >
              {t(managedEnabled ? '重试专用账号' : '启用专用自动维护账号')}
            </button>
          ) : null}
          {managedEnabled && !managed.error ? (
            <button type="button" className="chip" disabled={busy} onClick={() => void runAccountOp('managed', false)}>
              {t('关闭专用自动维护账号')}
            </button>
          ) : null}
          {account.loggedIn || account.configured ? (
            <button
              type="button"
              className="chip danger-action"
              disabled={busy}
              onClick={async () => {
                if (await confirmAction({ title: t('退出站点账号并清理会话') + '？', danger: true })) {
                  void runAccountOp('logout');
                }
              }}
            >
              {t('退出站点账号并清理会话')}
            </button>
          ) : null}
        </div>

        {accountSpec.managedAccount && managed.data !== undefined && !managed.error ? (
          <p className="muted">
            {managedEnabled
              ? t('专用账号已启用；未就绪时请重试，已保存的凭据会被复用。')
              : t('专用账号已关闭。关闭或退出不会删除已保存的专用凭据。')}
          </p>
        ) : null}
        {notice ? <p role="status" style={{ margin: 0 }}>{notice}</p> : null}

        {hasManualForm ? (
          hasWebLogin ? (
            <details className="account-sheet-manual">
              <summary>
                {t('站点登录')} · {t('从剪贴板解析')}
              </summary>
              {manualFormBody}
            </details>
          ) : (
            <div className="account-sheet-manual-open">{manualFormBody}</div>
          )
        ) : null}
      </div>
    </AdaptiveSheet>
  );
}
