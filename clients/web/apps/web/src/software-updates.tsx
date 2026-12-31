import { useEffect, useState } from 'react';
import { confirmAction, showToast } from '@hentai-park/design-system';
import { request, type Source } from './api.js';
import { t } from './i18n.js';

const path = '/api/v1/maintenance/software';
type Release = { current: string; latest: string; available: boolean; url: string; notes: string; managed: boolean };
type Checks = { sources?: { at: string; result?: { updates?: { entry: { key: string; version: string }; currentVersion: string }[] } } };
const autoKey = 'hp:autoAppUpdates';
const ignoreKey = 'hp:ignoredAppUpdate';
function saved(key: string) {
  try { return localStorage.getItem(key); } catch { return null; }
}
function remember(key: string, value: string) {
  try { localStorage.setItem(key, value); return true; }
  catch { showToast(t('操作失败，请重试'), 'danger'); return false; }
}
let lastNotice = '';
let lastPlugins = '';

export function UpdateNotices({ navigate, plugins }: { navigate: (url: string) => void; plugins?: Source[] }) {
  useEffect(() => {
    const controller = new AbortController();
    const signal = controller.signal;
    if (saved(autoKey) !== 'false') {
      void request<Release>(path, {signal}).then(result => {
        if (signal.aborted || !result.available || saved(autoKey) === 'false' ||
            result.latest === lastNotice || saved(ignoreKey) === result.latest) return;
        lastNotice = result.latest;
        showToast(t('发现软件新版本') + ' · ' + result.latest, 'info', {
          actionLabel: t('查看'), onAction: () => navigate('/settings?section=about&update=1'),
        });
      }).catch(() => {});
    }
    return () => controller.abort();
  }, [navigate]);
  useEffect(() => {
    if (!plugins) return;
    const versions = new Map(plugins.filter(item => item.installed !== false && !item.custom)
      .map(item => [item.source, item.version ?? item.manifest?.version]));
    const controller = new AbortController();
    const signal = controller.signal;
    // Startup maintenance can still be fetching the three indexes on the first read.
    const timers = [5000, 65000].map(delay => window.setTimeout(() => {
      void request<Checks>('/api/v1/maintenance', {signal}).then(({ sources }) => {
        const count = sources?.result?.updates?.filter(({ entry, currentVersion }) =>
          versions.get(entry.key) === currentVersion).length;
        if (!sources || !count || signal.aborted || lastPlugins === sources.at) return;
        lastPlugins = sources.at;
        showToast(t('发现 {count} 个插件更新', { count }), 'info', {
          actionLabel: t('查看'), onAction: () => navigate('/sources?updates=1'),
        });
      }).catch(() => {});
    }, delay));
    return () => { controller.abort(); timers.forEach(id => window.clearTimeout(id)); };
  }, [navigate, plugins]);
  return null;
}

export function SoftwareUpdates() {
  const [automatic, setAutomatic] = useState(() => saved(autoKey) !== 'false');
  const [release, setRelease] = useState<Release>();
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  async function check() {
    setBusy(true); setNotice(''); setRelease(undefined);
    try { setRelease(await request<Release>(path + '?manual=1')); }
    catch { setNotice(t('无法检查软件更新，请检查网络后重试')); }
    finally { setBusy(false); }
  }
  useEffect(() => {
    if (new URLSearchParams(location.search).get('update') === '1') void check();
  }, []);
  async function install(version: string) {
    if (!await confirmAction(t('升级会暂停服务并备份数据，确认继续？'))) return;
    setBusy(true);
    try {
      await request(path, { method: 'POST', body: JSON.stringify({ version }) });
      setNotice(t('已请求宿主机升级，请稍后刷新查看版本。'));
    } catch { setNotice(t('无法下载或安装更新，请重试或前往官方发布页')); }
    finally { setBusy(false); }
  }
  return <>
    <h3>{t('软件更新')}</h3>
    <label><input type="checkbox" checked={automatic} onChange={e => {
      if (remember(autoKey, String(e.target.checked))) setAutomatic(e.target.checked);
    }} /> {t('启动时检查软件更新')}</label>
    <div className="action-row">
      <button type="button" className="chip" disabled={busy} onClick={() => void check()}>{t('检查软件更新')}</button>
    </div>
    {release && <>
      <p>{release.available ? release.current + ' → ' + release.latest : release.current + ' · ' + t('软件已是最新版本')}</p>
      {release.available && <>
        <details><summary>{t('更新日志')}</summary><pre className="diagnostics">{release.notes}</pre></details>
        {!release.managed && <p>{t('请先备份数据和密钥，再由宿主机更新服务。')}</p>}
        <div className="action-row">
          {release.managed && <button type="button" className="primary-link" disabled={busy}
            onClick={() => void install(release.latest)}>{t('确认升级')}</button>}
          <a className="chip" href={release.url} target="_blank" rel="noreferrer">{t('官方发布页')}</a>
          <a className="chip" href="https://github.com/twobirdsfly/Hentai-Park/blob/main/clients/web/DEPLOYMENT.md" target="_blank" rel="noreferrer">{t('部署说明')}</a>
          <button className="chip" type="button" onClick={() => {
            if (remember(ignoreKey, release.latest)) setRelease(undefined);
          }}>{t('不再提醒')}</button>
        </div>
      </>}
    </>}
    <p role="status">{busy ? t('处理中…') : notice}</p>
  </>;
}
