import { DownloadLines } from './download-lines.js';
import { useState } from 'react';
import { AdaptiveSheet, showToast } from '@hentai-park/design-system';
import { chapterIdentityKey } from '@hentai-park/domain-model';
import { api } from '../api.js';
import { navigateClick } from '../app/app-context.js';
import { t } from '../i18n.js';
import { dedupeDownload, useBackDismissable, useDownloadTelemetry } from '../native.js';
import { errorMessage, useAsync, useServerVersion } from '../page-ui.js';

interface MediaDownloadButtonProps {
  source: string;
  workId: string;
  chapterId: string;
  mediaKind: 'video' | 'voice' | 'article';
  navigate: (to: string) => void;
}

const DownloadIcon = () => (
  <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
    <path d="M12 3v12m0 0-4-4m4 4 4-4" />
    <path d="M4 17v2a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-2" />
  </svg>
);

const CheckIcon = () => (
  <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
    <path d="M20 6 9 17l-5-5" />
  </svg>
);

export function MediaDownloadButton(props: MediaDownloadButtonProps) {
  return <DownloadControl key={chapterIdentityKey(props)} {...props} />;
}

function DownloadControl({ source, workId, chapterId, mediaKind, navigate }: MediaDownloadButtonProps) {
  const [choosing, setChoosing] = useState(false);
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const version = useServerVersion(['download.statusChanged', 'backup.restored', 'sync.required']);
  const identity = { source, workId, chapterId, variant: 'original' };
  const state = useAsync(signal => api.downloads(identity, signal), [source, workId, chapterId], undefined, { refreshKey: version });
  const task = state.data?.items.find(item => item.source === source && item.workId === workId &&
    item.chapterId === chapterId && item.variant === identity.variant);
  const completed = !state.error && task && !task.damaged && task.status === 'completed' ? task.taskId : undefined;
  const running = task?.status === 'running' || task?.status === 'queued';
  const telemetry = useDownloadTelemetry(task?.status === 'running');
  const action = task?.status === 'paused' ? 'resume' : task?.status === 'failed' && task.recoverable ? 'retry' : undefined;
  const manage = state.error || task?.damaged || (task && !completed && !running && !action);
  useBackDismissable(open && Boolean(completed), () => setOpen(false));

  async function activate(lines?: Map<string, string>) {
    if (busy || state.loading) return;
    if (manage || running) return navigate('/downloads');
    if (completed) return setOpen(true);
    if (mediaKind === 'video' && !task && !lines) return setChoosing(true);
    setBusy(true);
    try {
      const updated = task && action
        ? await api.downloadAction(task.taskId, action)
        : await dedupeDownload(identity, () => api.createDownload({...identity, lineKey: lines?.get(chapterId) || undefined}));
      if (updated.status === 'queued' || updated.status === 'running') {
        showToast(action ? t('已恢复后台下载') : t('已加入后台下载队列'), 'success', {
          actionLabel: t('查看下载'), onAction: () => navigate('/downloads'),
        });
      }
    } catch (error) {
      showToast(errorMessage(error), 'danger');
    } finally {
      setBusy(false);
    }
  }

  let label = mediaKind === 'article' ? t('下载全部内容') : t('下载');
  if (busy) label = t('正在提交…');
  else if (state.loading) label = t('正在加载');
  else if (manage) label = t('查看下载任务');
  else if (completed) label = t('已离线');
  else if (running) {
    const current = task.status === 'running' ? telemetry[task.taskId] : undefined;
    const total = current?.totalCount ?? task.totalCount;
    const progress = current?.completedCount ?? task.completedCount;
    const percent = total > 0 ? Math.min(99, Math.round(progress * 100 / total)) : 0;
    label = percent ? `${t('下载中')} ${percent}%` : t('下载中');
  } else if (action) label = action === 'resume' ? t('继续下载') : t('重试下载');

  const href = '/offline/' + encodeURIComponent(completed ?? '');
  return <>
    <button type="button" className="chip" title={label} data-download-status={completed ? "done" : running ? "active" : action} disabled={busy || state.loading} onClick={() => void activate()}>
      {completed ? <CheckIcon /> : <DownloadIcon />}
      <span>{label}</span>
    </button>
    {choosing && <DownloadLines source={source} workId={workId} chapters={[{chapterId, title: t('线路与清晰度')}]}
      cancel={() => setChoosing(false)} confirm={lines => { setChoosing(false); void activate(lines); }} />}
    {open && completed && <AdaptiveSheet open title={t('离线资源已就绪')} onClose={() => setOpen(false)}>
      <div className="action-row">
        <a className="chip" href={href} onClick={e => { setOpen(false); navigateClick(e, navigate, href); }}>
          {t('使用离线文件打开')}
        </a>
        <a className="chip" download href={api.downloadExportUrl(completed, 'raw')} onClick={() => setOpen(false)}>
          {t('保存文件到本地')}
        </a>
        <a className="chip" href="/downloads" onClick={e => { setOpen(false); navigateClick(e, navigate, '/downloads'); }}>
          {t('查看下载任务')}
        </a>
      </div>
    </AdaptiveSheet>}
  </>;
}
