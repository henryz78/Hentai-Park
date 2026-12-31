import { useEffect, useState, type FormEvent } from 'react';
import { request, type Session } from './api.js';
import { t } from './i18n.js';
import { errorMessage } from './page-ui.js';
import './instance-settings.css';

type Network = {
  version: number;
  proxy: string;
  hasProxyAuth: boolean;
  allowLocalProxy: boolean;
  doh: string;
  fakeIp: boolean;
  allowLoopback: boolean;
  lanOrigins: string[];
};

function CurrentPassword({ session }: { session: Session }) {
  if (session.mode !== 'server') return null;
  return <label>{session.hasAccount ? t('当前密码') : t('实例访问凭据')}
    <input name="currentPassword" type="password" autoComplete="current-password" required maxLength={4096} />
  </label>;
}

export function InstanceAccount({ session }: { session: Session }) {
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  if (session.mode !== 'server') return null;
  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    const data = new FormData(form);
    const password = String(data.get('password'));
    if (password !== data.get('confirm')) return setMessage(t('两次输入的密码不一致。'));
    if (password.trim().length < 12) return setMessage(t('密码至少需要 12 个字符。'));
    setBusy(true);
    setMessage('');
    try {
      await request('/api/v1/session/account', {
        method: 'POST',
        body: JSON.stringify({ username: data.get('username'), currentPassword: data.get('currentPassword'), password }),
      });
    } catch (error) {
      setMessage(errorMessage(error));
    } finally { setBusy(false); }
  }
  return <form className="settings-panel instance-settings" onSubmit={save}>
    <h2>{t('实例账号')}</h2>
    <p>{t('保存后，所有设备都需要用新账号和密码重新登录。')}</p>
    <label>{t('用户名')}
      <input name="username" defaultValue={session.username} autoComplete="username" required maxLength={64} pattern=".*\S.*" />
    </label>
    <CurrentPassword session={session} />
    <label>{t('新密码')}
      <input type="password" name="password" autoComplete="new-password" required minLength={12} maxLength={256} />
    </label>
    <small>{t('密码至少需要 12 个字符。')}</small>
    <label>{t('确认新密码')}
      <input type="password" name="confirm" autoComplete="new-password" required minLength={12} maxLength={256} />
    </label>
    {message && <p role="alert">{message}</p>}
    <div className="action-row">
      <button type="submit" className="primary-link" disabled={busy}>{t('保存并重新登录')}</button>
      <button type="reset" className="chip" disabled={busy} onClick={() => setMessage('')}>{t('撤销')}</button>
    </div>
  </form>;
}

const path = '/api/v1/instance/network';

export function InstanceNetwork({ session }: { session: Session }) {
  const [value, setValue] = useState<Network>();
  const [refresh, setRefresh] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [saved, setSaved] = useState(false);
  useEffect(() => {
    const ctrl = new AbortController();
    setBusy(true);
    setError('');
    setSaved(false);
    void request<Network>(path, { signal: ctrl.signal }).then(data => {
      if (!ctrl.signal.aborted) setValue(data);
    }).catch(reason => {
      if (!ctrl.signal.aborted) setError(errorMessage(reason));
    }).finally(() => { if (!ctrl.signal.aborted) setBusy(false); });
    return () => ctrl.abort();
  }, [refresh]);

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!value || busy) return;
    const data = new FormData(event.currentTarget);
    setBusy(true);
    setError('');
    setSaved(false);
    try {
      const next = await request<Network>(path, {
        method: 'PUT',
        body: JSON.stringify({
          version: value.version, currentPassword: data.get('currentPassword'),
          proxy: data.get('proxy'), clearProxyAuth: data.has('clearProxyAuth'),
          allowLocalProxy: data.has('allowLocalProxy'), doh: data.get('doh'), fakeIp: data.has('fakeIp'),
          allowLoopback: data.has('allowLoopback'),
          lanOrigins: String(data.get('lanOrigins')).split(/\s+/).filter(Boolean),
        }),
      });
      setValue(next);
      setSaved(true);
    } catch (reason) { setError(errorMessage(reason)); }
    finally { setBusy(false); }
  }
  return <form className="settings-panel instance-settings" key={refresh + ':' + value?.version}
      onSubmit={save} onChange={() => setSaved(false)}>
    <h2>{t('实例网络')}</h2>
    <p>{t('保存后立即应用于本实例的新请求。')}</p>
    {value && <fieldset disabled={busy}>
      <label>{t('出站代理')}
        <input type="url" name="proxy" dir="ltr" autoComplete="off" defaultValue={value.proxy}
          placeholder="http://proxy.example.org:8080" />
      </label>
      <small>{t('支持 HTTP 和 HTTPS 代理，留空直连。')}</small>
      {value.hasProxyAuth && <label>{t('移除已保存的代理凭据')}
        <input type="checkbox" name="clearProxyAuth" />
      </label>}
      <label>{t('允许内网代理')}
        <input type="checkbox" role="switch" name="allowLocalProxy" defaultChecked={value.allowLocalProxy} />
      </label>
      <label>{t('自定义 DoH')}
        <input type="url" name="doh" dir="ltr" autoComplete="off" defaultValue={value.doh}
          placeholder="https://dns.google/dns-query" />
      </label>
      <small>{t('留空使用系统 DNS。使用代理时由代理解析。')}</small>
      <label>{t('允许 TUN Fake-IP')}
        <input type="checkbox" role="switch" name="fakeIp" defaultChecked={value.fakeIp} />
      </label>
      <h3>{t('酒馆模型')}</h3>
      <label>{t('允许回环地址')}
        <input type="checkbox" role="switch" name="allowLoopback" defaultChecked={value.allowLoopback} />
      </label>
      <label>{t('可信内网模型地址')}
        <textarea name="lanOrigins" dir="ltr" spellCheck={false} rows={3} defaultValue={value.lanOrigins.join('\n')}
          placeholder={'http://ollama:11434\nhttps://192.168.1.20:8443'} />
      </label>
      <small>{t('每行填写一个协议、主机和端口，不含路径。HTTP 会明文传输对话，不能使用密钥。')}</small>
      <CurrentPassword session={session} />
    </fieldset>}
    {saved && <p role="status">{t('设置已保存')}</p>}
    {error && <p role="alert">{error}</p>}
    <div className="action-row">
      {value && <button type="submit" className="primary-link" disabled={busy}>{t('保存网络设置')}</button>}
      {value && <button type="reset" className="chip" disabled={busy}
        onClick={() => { setError(''); setSaved(false); }}>{t('撤销')}</button>}
      {error && <button type="button" className="chip" onClick={() => { setValue(undefined); setRefresh(n => n + 1); }}>{t('加载最新设置')}</button>}
      {busy && <span role="status">{value ? t('正在保存…') : t('加载中…')}</span>}
    </div>
  </form>;
}
