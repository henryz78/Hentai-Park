import { useContext, useEffect, useState } from 'react';
import { request } from './api.js';
import { AppNavigate, navigateClick } from './app/app-context.js';
import { t } from './i18n.js';

type Task = {
  at: string;
  status: 'completed' | 'failed';
  result?: { updates?: Array<{ entry: { key: string; version: string } }> };
};

export function MaintenanceStatus() {
  const navigate = useContext(AppNavigate);
  const [value, setValue] = useState<Partial<Record<'backup' | 'library' | 'sources', Task>>>();
  const [error, setError] = useState('');
  const [files, setFiles] = useState<string[]>([]);
  useEffect(() => {
    const report = (reason: Error) => setError(reason.message);
    void request<{ items: string[] }>('/api/v1/maintenance/backups').then(response => setFiles(response.items)).catch(report);
    void request<NonNullable<typeof value>>('/api/v1/maintenance').then(setValue).catch(report);
  }, []);
  const rows = (['backup', 'library', 'sources'] as const).flatMap(key => {
    const item = value?.[key];
    if (!item || !['completed', 'failed'].includes(item.status)) return [];
    const date = new Date(item.at);
    return [<li key={key}>
      <strong>{t(key === 'backup' ? '备份' : key === 'library' ? '收藏更新' : '站点更新')}</strong>
      <span>{t(item.status === 'completed' ? '已完成' : '失败')}</span>
      {item.at && Number.isFinite(date.valueOf()) && <time dateTime={item.at}>{date.toLocaleString()}</time>}
      {item.result?.updates?.map(({ entry }) => {
        const href = '/source/' + encodeURIComponent(entry.key);
        return <a key={entry.key} href={href} onClick={event => navigateClick(event, navigate, href)}>{entry.key} · {entry.version}</a>;
      })}
    </li>];
  });
  return <details>
    <summary>{t('自动任务状态')}</summary>
    {rows.length > 0 && <ul className="maintenance-list">{rows}</ul>}
    {error && <p role="status">{error}</p>}
    {value && !error && !rows.length && !files.length && <p className="muted">{t('暂无内容')}</p>}
    {files.length > 0 && <ul>{files.map(name => <li key={name}>
      <a href={'/api/v1/maintenance/backups/' + encodeURIComponent(name)} download>{name}</a>
    </li>)}</ul>}
  </details>;
}
