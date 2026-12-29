import { lineTitle } from '../shared/download-lines.js';
import { FolderBooks } from '../folder-books.js';
import { uuid } from '../uuid.js';
import { useContext, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { AdaptiveSheet, StatusMessage, confirmAction } from '@hentai-park/design-system';
import { allPages, api, request, requestErrorMessage, type DownloadTask } from '../api.js';
import { navigateClick, SourceCatalog } from '../app/app-context.js';
import { mediaLabels } from '../browse-ui.js';
import { DownloadExtras, ImportComic } from '../data-controls.js';
import { CoverImage } from '../cover-image.js';
import { CategoryEditor } from '../collection-controls.js';
import { t } from '../i18n.js';
import { usePreferences } from '../preferences.js';
import { useDownloadTelemetry } from '../native.js';
import { PageHeader, StateView, errorMessage, useAsync, useServerVersion } from '../page-ui.js';
import { GameDownloadList } from './game-download-list.js';
import { SelectionExit, ShelfTools, useSelectionCancel } from '../shared/shelf-tools.js';
import { StopRecording } from '../recording-controls.js';

type PdfPlan = { pages: number; maxPages: number; maxVolumeBytes: number; defaultPages: number; needsSplit: boolean };

function PdfExportOptions({ href, close }: { href: string; close: () => void }) {
  const [revision, refresh] = useState(0);
  const [draft, setDraft] = useState<string>();
  const url = new URL(href, window.location.origin);
  const previous = url.searchParams.get('pagesPerFile');
  const snapshot = useAsync((signal) => {
    const endpoint = url.pathname.slice(url.pathname.indexOf('/api/v1/'));
    return request<PdfPlan>(endpoint + '?format=pdf&preview=1', { signal });
  }, [href, revision]);
  const plan = snapshot.data;
  const value = draft ?? (plan ? previous ?? String(plan.defaultPages) : '');
  const needsSplit = plan?.needsSplit && Number(value) === 0;
  const valid = plan && /^\d{1,4}$/.test(value) && !needsSplit && Number(value) <= plan.maxPages;
  const submit = () => {
    if (!valid) return;
    // A per-export choice must not change the user's global default, including
    // when the browser later redirects here because a file went missing.
    url.searchParams.set('pagesPerFile', String(Number(value)));
    window.location.assign(url.href);
    close();
  };
  const whole = url.pathname.includes('/api/v1/works/');
  return (
    <AdaptiveSheet open title={whole ? t('整部PDF') : t('导出PDF')} onClose={close}>
      <form onSubmit={event => { event.preventDefault(); submit(); }}>
        <label>{t('每个 PDF 页数（0 为不分卷）')}
          <input required type="number" min={plan?.needsSplit ? 1 : 0} max={plan?.maxPages} step={1} value={value}
            disabled={!plan} onChange={event => setDraft(event.currentTarget.value)} />
        </label>
        {plan && <p>{t('已下载 {count} 页。每卷最多 {limit} 页，原图合计不超过 {size} MiB。', {
          count: plan.pages, limit: plan.maxPages, size: plan.maxVolumeBytes / 1048576,
        })}</p>}
        {plan && !valid && <p role="alert">
          {(needsSplit || Number(value) > plan.maxPages) && t('超过单卷上限，请分卷导出。')}{' '}
          <button type="button" className="chip" onClick={() => setDraft(String(plan.maxPages))}>
            {t('每卷 {count} 页', { count: plan.maxPages })}
          </button>
        </p>}
        {snapshot.error ? <p role="alert">{errorMessage(snapshot.error)}</p> : null}
        <div className="action-row">
          <button className="primary-link" type="submit" disabled={!valid}>{t('导出PDF')}</button>
          <button className="chip" type="button" onClick={close}>{t('取消')}</button>
          {snapshot.error ? <button className="chip" type="button" onClick={() => refresh(current => current + 1)}>{t('重试')}</button> : null}
        </div>
      </form>
    </AdaptiveSheet>
  );
}

function DownloadLineOptions({ task, close, saved }: { task: DownloadTask; close: () => void; saved: () => void }) {
  const [revision, refresh] = useState(0);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState('');
  const endpoint = '/api/v1/downloads/' + encodeURIComponent(task.taskId);
  const state = useAsync(() => request<{version:number;items:{key:string;label:string;format?:string;quality?:number}[]}>(endpoint+'/lines'), [endpoint, revision]);
  async function choose(key:string) {
    if (!state.data || busy) return;
    setBusy(true);
    setFailure('');
    try {
      await request(endpoint+'/line', {method:'POST',body:JSON.stringify({key,version:state.data.version,requestKey:uuid()})});
      saved();
    } catch (error) {
      setFailure(errorMessage(error));
    } finally {
      setBusy(false);
    }
  }
  return <AdaptiveSheet open title={t('线路与清晰度')} onClose={() => { if (!busy) close(); }}>
    <p>{task.workTitle} · {task.chapterTitle}</p>
    {state.loading && <p role="status">{t('正在读取播放线路')}</p>}
    {state.data?.items.map(line=><button key={line.key} className="chip" disabled={busy}
      onClick={()=>void choose(line.key)}>{lineTitle(line)}</button>)}
    {(state.error || failure) && <p role="alert">{failure || errorMessage(state.error)}{' '}
      <button className="chip" disabled={busy} onClick={()=>{setFailure('');refresh(value=>value+1);}}>{t('重新加载线路')}</button></p>}
  </AdaptiveSheet>;
}

function elapsed(seconds: number) {
  const whole = Math.floor(seconds);
  return Math.floor(whole / 60) + ':' + String(whole % 60).padStart(2, '0');
}

function recordingProgress(task: DownloadTask) {
  const recording = task.recording;
  if (!recording || recording.recordedSeconds === undefined) return null;
  return t('已录 {value0} · 上限 {value1}', {
    value0: elapsed(recording.recordedSeconds), value1: elapsed(recording.durationSeconds),
  });
}

const sizeFormatter = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 1 });

export function DownloadsPage({ navigate, active }: { navigate: (url: string, replace?: boolean) => void; active:boolean }) {
  const prefs = usePreferences();
  const grid = prefs.settings.downloadDisplay === 'grid';
  const version = useServerVersion(['download.statusChanged', 'plugin.installed', 'account.updated', 'backup.restored', 'sync.required']);
  const telemetry = useDownloadTelemetry(active);
  const [gamesEmpty, setGamesEmpty] = useState(false);
  const [reload, setReload] = useState(0);
  const [pdfExport, setPdfExport] = useState<string>();
  const [lineTask, setLineTask] = useState<DownloadTask>();
  const retry = () => setReload(value => value + 1);
  const state = useAsync(() => allPages(api.downloads), [version, reload], undefined, { cacheKey: 'downloads' });
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [previous, setPrevious] = useState<DownloadTask[]>([]);
  const [selectedTasks, setSelectedTasks] = useState<string[]>([]);
  const [expandedWorks, setExpandedWorks] = useState<string[]>([]);
  const [batchBusy, setBatchBusy] = useState(false);

  useEffect(() => {
    if (state.data) setPrevious(state.data);
  }, [state.data]);
  const items = (state.data ?? previous).map((task) => {
    const live = task.status === 'running' ? telemetry[task.taskId] : undefined;
    return live
      ? {
          ...task,
          bytes: live.bytes ?? task.bytes,
          completedCount: live.completedCount ?? task.completedCount,
          totalCount: live.totalCount ?? task.totalCount,
          speed: live.speed !== undefined ? live.speed : task.speed,
          recording: task.recording && live.recordedSeconds !== undefined
            ? {...task.recording, recordedSeconds: Math.max(task.recording.recordedSeconds ?? 0, live.recordedSeconds)}
            : task.recording,
        }
      : task;
  });

  const sourceState = useContext(SourceCatalog);
  const sourceLabel = (id: string) => String(sourceState.data?.find((item) => item.source === id)?.manifest?.name ?? id);

  const params = new URLSearchParams(window.location.search);
  const query = params.get('q') ?? '';
  const kind = params.get('kind') ?? '';
  const status = params.get('status') ?? '';
  const source = params.get('source') ?? '';
  function exportUrl(site: string, work: string, format: 'pdf' | 'cbz', split?: string | null, task?: string | null) {
    const url = new URL(task ? api.downloadExportUrl(task, format) : api.workExportUrl(site, work, format), window.location.origin);
    for (const key of ['status', 'kind', 'q', 'source']) {
      const value = params.get(key);
      if (value) url.searchParams.set(key, value);
    }
    if (format === 'pdf' && split != null) url.searchParams.set('pagesPerFile', split);
    return url.href;
  }
  const exportSource = params.get('exportSource');
  const exportWork = params.get('exportWork');
  const exportTask = params.get('exportTask');
  const exportFormat = params.get('exportFormat');
  const exportRetry = exportSource && exportWork && (exportFormat === 'pdf' || exportFormat === 'cbz')
    ? exportUrl(exportSource, exportWork, exportFormat, params.get('pagesPerFile'), exportTask) : undefined;
  useEffect(() => setSelectedTasks([]), [active]);

  const filter = (name: string, value: string) => {
    const next = new URLSearchParams(window.location.search);
    if (value) next.set(name, value);
    else next.delete(name);
    navigate('/downloads' + (next.size ? '?' + next : ''), name === 'q');
  };

  const visible = items.filter(
    (item) =>
      (!query || [item.workTitle, item.chapterTitle, item.workId].join(' ').toLocaleLowerCase().includes(query.toLocaleLowerCase())) &&
      (!kind || item.mediaKind === kind) &&
      (!status || item.status === status) &&
      (!source || item.source === source),
  );

  const grouped = new Map<string, DownloadTask[]>();
  const selectedSet = new Set(selectedTasks);
  const selected = visible.filter((task) => !task.damaged && selectedSet.has(task.taskId));
  const { origin, cancelSelection } = useSelectionCancel(active && selected.length > 0 && !batchBusy, setSelectedTasks);
  const selectionKey = JSON.stringify(selected.map(task => [task.taskId, task.createdAt]));
  const currentTargets = useRef('');
  useLayoutEffect(() => {
    currentTargets.current = selectionKey;
    return () => { currentTargets.current = ''; };
  }, [selectionKey]);
  useEffect(() => {
    const valid = new Set(selected.map(task => task.taskId));
    setSelectedTasks(ids => ids.every(id => valid.has(id)) ? ids : ids.filter(id => valid.has(id)));
  }, [selectionKey]);
  const pausable = selected.filter(task => eligible(task, 'pause')).length;
  const resumable = selected.filter(task => eligible(task, 'resume')).length;
  for (const item of visible) {
    if (item.damaged) continue;
    const key = JSON.stringify([item.source, item.workId]);
    const list = grouped.get(key);
    if (list) list.push(item);
    else grouped.set(key, [item]);
  }

  const size = (bytes: number) => {
    const value = Math.max(0, Number.isFinite(bytes) ? bytes : 0);
    const unit = value >= 1073741824 ? 'GiB' : value >= 1048576 ? 'MiB' : value >= 1024 ? 'KiB' : 'B';
    const divisor = unit === 'GiB' ? 1073741824 : unit === 'MiB' ? 1048576 : unit === 'KiB' ? 1024 : 1;
    return sizeFormatter.format(value / divisor) + ' ' + unit;
  };

  const statusNames: Record<string, string> = {
    queued: t('等待下载'),
    running: t('下载中'),
    paused: t('已暂停'),
    completed: t('已完成'),
    failed: t('下载失败'),
    cancelling: t('正在取消'),
    cancelled: t('已取消'),
  };

  const run = async (item: DownloadTask, action: 'pause' | 'resume' | 'retry' | 'cancel' | 'delete') => {
    const id = item.taskId;
    if (!id || busy || batchBusy) return;
    if (action === 'delete') {
      const ok = await confirmAction({
        title: t('删除任务及其本地文件？'),
        description: `${item.workTitle} · ${item.chapterTitle} — ${item.source === '_local'
          ? t('将删除书库中的导入副本，原始归档会保留。')
          : t('已下载的文件也会一并删除。')}`,
        confirmLabel: t('删除'),
        danger: true,
      });
      if (!ok) return;
    }
    setBusy(id);
    setError('');
    try {
      if (action === 'delete') await api.deleteDownload(id);
      else await api.downloadAction(id, action);
    } catch (reason) {
      setError(errorMessage(reason));
    } finally {
      setBusy('');
    }
  };

  async function removeDamaged(task: DownloadTask) {
    if (!await confirmAction({
      title: t('移除损坏的下载记录？'),
      description: t('只移除无法恢复的下载记录，保留本地文件。'),
      confirmLabel: t('移除记录'), danger: true,
    })) return;
    setBusy(task.taskId);
    setError('');
    try {
      await api.removeDamagedDownload(task.taskId, task.version);
    } catch (reason) {
      setError(errorMessage(reason));
    } finally {
      setBusy('');
      retry();
    }
  }

  function eligible(task: DownloadTask, action: 'pause' | 'resume' | 'delete') {
    if (task.damaged) return false;
    if (action !== 'delete' && (task.recording || task.source === '_local')) return false;
    if (action === 'pause') return task.status === 'queued' || task.status === 'running';
    if (action === 'resume') return task.status === 'paused' || (task.status === 'failed' && task.recoverable);
    return true;
  }
  const batch = async (action: 'pause' | 'resume' | 'delete', scope = selected) => {
    const targets = scope.filter(task => eligible(task, action));
    if (!targets.length || batchBusy || busy) return;
    if (action === 'delete') {
      const ok = await confirmAction({
        title: t('删除所选任务及其本地文件？') + ' · ' + targets.length,
        description: targets.map((item) => [item.workTitle || item.workId, item.chapterTitle || item.chapterId].join(' · ')).join('\n'),
        confirmLabel: t('删除'),
        danger: true,
      });
      if (!ok) return;
      if (currentTargets.current !== selectionKey) {
        setError(t('选择已变化，请重新确认。'));
        return;
      }
    }
    setBatchBusy(true);
    setError('');
    try {
      const results = await Promise.allSettled(targets.map(task => {
        if (action === 'delete') return api.deleteDownload(task.taskId);
        return api.downloadAction(task.taskId, action === 'resume' && task.status === 'failed' ? 'retry' : action);
      }));
      if (action === 'delete') {
        const removed = new Set(targets.filter((_, index) => results[index]?.status === 'fulfilled').map(task => task.taskId));
        setSelectedTasks(current => current.filter(id => !removed.has(id)));
      }
      const failure = results.find((result) => result.status === 'rejected');
      if (failure) setError(errorMessage(failure.reason));
      window.dispatchEvent(new Event('hp:invalidate'));
    } finally {
      setBatchBusy(false);
    }
  };

  const filtered = Boolean(query || kind || status || source);
  const pauseCount = visible.filter(task => eligible(task, 'pause')).length;
  const resumeCount = visible.filter(task => eligible(task, 'resume')).length;
  const statusLabel = (task: DownloadTask) => {
    if (task.recording && (task.status === 'running' || task.status === 'queued')) {
      if (task.recording.stopRequested) return t('正在保存已录内容');
      if (task.status === 'running') return t('录制中');
    }
    return statusNames[task.status] ?? task.status;
  };

  return (
    <>
      {pdfExport ? <PdfExportOptions href={pdfExport} close={() => setPdfExport(undefined)} /> : null}
      {lineTask && <DownloadLineOptions task={lineTask} close={() => setLineTask(undefined)} saved={() => {setLineTask(undefined);retry();}} />}
      <PageHeader title={t('下载')}>
        {state.loading || state.error ? (
          <span className="muted" aria-label={t('下载列表同步状态')}>
            {state.error ? t('更新失败') : t('正在同步')}
          </span>
        ) : null}
      </PageHeader>
      <GameDownloadList active={active} onEmpty={setGamesEmpty} />
      <ShelfTools title={t('搜索')} value={query} onChange={value => filter('q', value)}
        total={visible.length} lookup={items.length > 0} filtered={Boolean(kind || status || source)}>
        <details className="browse-tools download-import">
          <summary>{t('导入本地漫画')}</summary>
          <ImportComic />
          <FolderBooks />
        </details>
        {items.length > 0 && (
          <div className="filter-row">
            <label>
              {t('下载视图')}
              <select value={grid ? 'grid' : 'list'} disabled={!prefs.ready}
                onChange={event => void prefs.save({downloadDisplay:event.target.value})}>
                <option value="list">{t('列表')}</option>
                <option value="grid">{t('网格')}</option>
              </select>
            </label>
            <label>
              {t('媒体类型')}
              <select aria-label={t('媒体类型')} value={kind} onChange={(event) => filter('kind', event.target.value)}>
                <option value="">{t('全部')}</option>
                {Object.entries(mediaLabels).map(([value, label]) => (
                  <option key={value} value={value}>
                      {t(label)}
                  </option>
                ))}
              </select>
            </label>
            <label>
              {t('状态')}
              <select aria-label={t('状态')} value={status} onChange={(event) => filter('status', event.target.value)}>
                <option value="">{t('全部')}</option>
                {Object.entries(statusNames).map(([value, label]) => (
                  <option key={value} value={value}>
                    {label}
                  </option>
                ))}
              </select>
            </label>
            <label>
              {t('站点')}
              <select aria-label={t('站点')} value={source} onChange={(event) => filter('source', event.target.value)}>
                <option value="">{t('全部')}</option>
                {[...new Set(items.map((item) => item.source))].map((value) => (
                  <option key={value} value={value}>
                    {sourceLabel(value)}
                  </option>
                ))}
              </select>
            </label>
          </div>
        )}
        {!selected.length && (pauseCount > 0 || resumeCount > 0) && (
          <div className="action-row">
            {filtered && <span>{t('当前结果')}</span>}
            {pauseCount > 0 && <button className="chip" disabled={batchBusy || !!busy}
              onClick={() => void batch('pause', visible)}>{t(filtered ? '暂停' : '全部暂停')} · {pauseCount}</button>}
            {resumeCount > 0 && <button className="chip" disabled={batchBusy || !!busy}
              onClick={() => void batch('resume', visible)}>{t(filtered ? '恢复' : '全部继续')} · {resumeCount}</button>}
          </div>
        )}
      </ShelfTools>
      {items.length > 0 && <>
        {selected.length ? (
          <div className="selection-toolbar action-row" role="group" aria-label={t('下载')} aria-busy={batchBusy}>
            <strong aria-live="polite">{t('已选 {value0}', { value0: selected.length })}</strong>
            {pausable > 0 && <button className="chip" disabled={batchBusy || !!busy} onClick={() => void batch('pause')}>
              {t('暂停')} · {pausable}
            </button>}
            {resumable > 0 && <button className="chip" disabled={batchBusy || !!busy} onClick={() => void batch('resume')}>
              {t('恢复')} · {resumable}
            </button>}
            <button className="chip danger-action" disabled={batchBusy || !!busy} onClick={() => void batch('delete')}>
              {t('删除')} · {selected.length}
            </button>
            <SelectionExit busy={batchBusy} cancel={cancelSelection} />
          </div>
        ) : null}
        {!visible.length && <button type="button" className="chip" onClick={() => navigate('/downloads')}>{t('清除筛选')}</button>}
      </>}

      {exportRetry && (
        <StatusMessage tone="danger" title={t('下载操作失败')}>
          {items.find((item) => item.source === exportSource && item.workId === exportWork)?.workTitle ?? exportWork}
          {' · '}{exportFormat?.toUpperCase()}{' '}
          {params.get('exportError') === 'PDF_REQUIRES_CLIENT_TRANSCODE' && exportSource && exportWork ? <>
            {t('此图片格式无法直接导出为 PDF，请改用 CBZ。')}{' '}
            <a className="chip" href={exportUrl(exportSource, exportWork, 'cbz', null, exportTask)}>{exportTask ? t('导出CBZ') : t('整部CBZ')}</a>
          </> : <a className="chip" href={exportRetry} onClick={event => {
            if (exportFormat === 'pdf') {
              event.preventDefault();
              setPdfExport(exportRetry);
            }
            const clean = new URL(window.location.href);
            for (const key of ['exportSource', 'exportWork', 'exportTask', 'exportFormat', 'exportError', 'pagesPerFile']) clean.searchParams.delete(key);
            navigate(clean.pathname + clean.search);
          }}>{t('重试下载')}</a>}
        </StatusMessage>
      )}
      {error ? (
        <StatusMessage tone="danger" title={t('下载操作失败')}>
          {error}
        </StatusMessage>
      ) : null}
      {state.error && items.length ? (
        <StatusMessage tone="warning" title={t('下载列表刷新失败')}>
          {t('当前保留上次读取的进度。')}
          {errorMessage(state.error)}
        </StatusMessage>
      ) : null}

      <StateView
        loading={state.loading && !items.length}
        error={items.length ? undefined : state.error}
        empty={!state.loading && !state.error && !visible.length && (items.length > 0 || gamesEmpty)}
        emptyDetail={items.length ? undefined : t('从作品详情页下载，或导入本地漫画。')}
      >
        {prefs.error && <StatusMessage title={t('更新失败')}>{prefs.error}</StatusMessage>}
        {visible.filter(task => task.damaged).map(task => (
          <section key={task.taskId} data-damaged-download className="download-work-card">
            <h2>{t('下载记录恢复失败')}</h2>
            <p>{task.workTitle} · {task.chapterTitle}</p>
            <p>{t('原始记录和本地文件已保留，可以重试或仅移除记录。')}</p>
            <div className="action-row">
              <button className="chip" disabled={state.refreshing} onClick={retry}>{t('重试')}</button>
              <button className="chip danger-action" disabled={busy === task.taskId}
                onClick={() => void removeDamaged(task)}>{t('移除记录')}</button>
            </div>
          </section>
        ))}
        <div className={grid ? 'downloads-grid' : 'downloads-list'}>
        {[...grouped].map(([key, group]) => {
          const head = group[0]!;
          const recording = group.find(item => item.recording && item.status === 'running') ??
            group.find(item => item.recording && item.status !== 'completed');
          const totalFiles = group.reduce((acc, row) => acc + Math.max(1, row.totalCount || 1), 0);
          const doneFiles = group.reduce(
            (acc, row) => acc + (row.status === 'completed' ? Math.max(1, row.totalCount || 1) : row.completedCount || 0),
            0,
          );
          const progressPct = Math.min(100, Math.round((doneFiles / Math.max(1, totalFiles)) * 100));
          const totalBytes = group.reduce((acc, row) => acc + (row.bytes || 0), 0);
          const activeSpeed = group.reduce((acc, row) => acc + (row.status === 'running' && row.speed ? row.speed : 0), 0);
          const completedChapters = group.filter((row) => row.status === 'completed').length;
          const isOpen = group.length === 1 || expandedWorks.includes(key);
          const groupSelected = group.filter(task => selectedSet.has(task.taskId)).length;
          const workHref = '/work/' + [head.source, head.workId].map(encodeURIComponent).join('/');

          const saved = group.filter(task => task.status === 'completed' || task.completedCount > 0)
            .sort((a, b) => (b.lastReadAt ?? '').localeCompare(a.lastReadAt ?? '') ||
              (a.chapterSort ?? Infinity) - (b.chapterSort ?? Infinity))[0];
          const readerHref = saved && '/offline/' + encodeURIComponent(saved.taskId) +
            (saved.status === 'completed' ? '' : '?incomplete=1');
          const coverHref = (grid && readerHref) || workHref;
          const titleHref = (!grid && readerHref) || workHref;

          return (
            <section className="download-work-card" key={key}>
              <div className="download-work-header">
                <div className="download-cover">
                  <div className="download-thumbnail">
                    {head.coverAuthorization && <CoverImage authorization={head.coverAuthorization} alt="" scope="cards" />}
                    <a className="download-cover-target" href={coverHref}
                      aria-label={(grid && readerHref ? t('开始阅读') : t('作品详情')) + ' · ' + (head.workTitle || head.workId)}
                      onClick={e => navigateClick(e, navigate, coverHref)} />
                  </div>
                </div>

                <div style={{ minWidth: 0 }}>
                  <h2 style={{ margin: '0 0 4px', fontSize: 17, overflowWrap: 'anywhere' }}>
                    <a href={titleHref} onClick={(e) => navigateClick(e, navigate, titleHref)}>
                      {head.workTitle || head.workId}
                    </a>
                  </h2>
                  <p className="chapter-state" style={{ margin: 0 }}>
                    {sourceLabel(head.source)}
                    {!recording && totalFiles > 0 && <> · {progressPct}%</>}
                    {group.length > 1 && <>
                      {' · '}{recording ? statusLabel(recording) : <>{completedChapters}/{group.length} {t('章节')}</>}
                      {' · '}{size(totalBytes)}{activeSpeed > 0 ? ` · ${size(activeSpeed)}/s` : ''}
                    </>}
                  </p>
                  {!recording && totalFiles > 0 && progressPct < 100 && (
                    <progress aria-label={t('下载进度')} value={doneFiles} max={totalFiles} />
                  )}
                </div>

                <div className="action-row" style={{ margin: 0 }}>
                  <CategoryEditor source={head.source} workId={head.workId} title={head.workTitle || head.workId} label={t('选择分类')} />
                  {completedChapters > 0 && head.mediaKind === 'comic' && group.length > 1 ? (
                    <>
                      <a className="chip" href={exportUrl(head.source, head.workId, 'cbz')}>
                        {t('整部CBZ')}
                      </a>
                      <a className="chip" href={exportUrl(head.source, head.workId, 'pdf')} onClick={event => {
                        if (event.button || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
                        event.preventDefault();
                        setPdfExport(event.currentTarget.href);
                      }}>
                        {t('整部PDF')}
                      </a>
                    </>
                  ) : null}
                  {group.length > 1 ? (
                    <button
                      type="button"
                      className="chip"
                      aria-expanded={isOpen}
                      onClick={() =>
                        setExpandedWorks((prev) => (prev.includes(key) ? prev.filter((k) => k !== key) : [...prev, key]))
                      }
                    >
                      {isOpen ? t('收起') : t('展开')} ({group.length})
                      {!isOpen && groupSelected > 0 && ' · ' + t('已选 {value0}', { value0: groupSelected })}
                    </button>
                  ) : null}
                </div>
              </div>

              {isOpen ? (
                <ul className="chapter-list" aria-busy={state.loading}>
                  {group.map((item) => {
                    const id = item.taskId;
                    const total = item.totalCount ?? 0;
                    const canOpenPartial = item.completedCount > 0 && item.status !== 'completed';
                    const offlineHref =
                      '/offline/' + encodeURIComponent(id) + (canOpenPartial ? '?incomplete=1' : '');
                    return (
                      <li key={id}>
                        <div className="download-select" style={{ display: 'flex', alignItems: 'center', gap: 10, flex: 1, minWidth: 0 }}>
                          <input
                            type="checkbox"
                            aria-label={[t('选择下载任务'), item.workTitle || item.workId, item.chapterTitle || item.chapterId].join(' · ')}
                            checked={selectedTasks.includes(id)}
                            disabled={batchBusy}
                            onChange={event => {
                              origin.current = event.currentTarget;
                              setSelectedTasks(value => value.includes(id) ? value.filter(x => x !== id) : [...value, id]);
                            }}
                          />
                          <span style={{ minWidth: 0 }}>
                            {item.status === 'completed' || canOpenPartial ? (
                              <a
                                className="download-content-link"
                                href={offlineHref}
                                onClick={(event) => navigateClick(event, navigate, offlineHref)}
                              >
                                <strong>{item.chapterTitle ?? item.chapterId}</strong>
                              </a>
                            ) : (
                              <strong>{item.chapterTitle ?? item.chapterId}</strong>
                            )}
                            <small className="chapter-state">
                              {size(item.bytes)}
                              {item.status === 'running' && item.speed !== null ? t(' · 速度：') + size(item.speed) + '/s' : null}
                              {' · '}
                              {item.recording
                                ? recordingProgress(item) ?? t('录制直播')
                                : (item.completedCount ?? 0) + (total ? ' / ' + total : '')}
                            </small>
                            {item.failureCode ? (
                              <div className="chapter-state">
                                <p>{requestErrorMessage(item.failureCode)}</p>
                              </div>
                            ) : null}
                            {group.length > 1 && total && !item.recording ? <progress max={total} value={item.completedCount ?? 0} aria-label={t('下载进度')} /> : null}
                          </span>
                        </div>
                        <div className="action-row">
                          <b>{statusLabel(item)}</b>
                          {item.status === 'completed' && (
                            <a className="primary-link" href={offlineHref} onClick={e => navigateClick(e, navigate, offlineHref)}>
                              {t('离线打开')}
                            </a>
                          )}
                          {canOpenPartial ? (
                            <a
                              className="chip"
                              href={offlineHref}
                              onClick={(e) => navigateClick(e, navigate, offlineHref)}
                            >
                              {t('边下边读')}
                            </a>
                          ) : null}
                          {eligible(item, 'pause') ? (
                            <button className="chip" disabled={batchBusy || !!busy} onClick={() => void run(item, 'pause')}>
                              {t('暂停')}
                            </button>
                          ) : null}
                          {eligible(item, 'resume') && item.status === 'paused' ? (
                            <button className="chip" disabled={batchBusy || !!busy} onClick={() => void run(item, 'resume')}>
                              {t('恢复')}
                            </button>
                          ) : null}
                          {item.mediaKind === 'video' && !item.recording && ['paused','failed'].includes(item.status) &&
                            <button className="chip" onClick={()=>setLineTask(item)}>{t('线路与清晰度')}</button>}
                          {eligible(item, 'resume') && item.status === 'failed' ? (
                            <button className="chip" disabled={batchBusy || !!busy} onClick={() => void run(item, 'retry')}>
                              {t('重试')}
                            </button>
                          ) : null}
                          <StopRecording task={item} />
                          <details className="download-extra">
                            <summary>{t('更多')}</summary>
                            <div className="action-row">
                            {['queued', 'running', 'paused', 'failed'].includes(item.status) ? (
                              <button className="chip" disabled={batchBusy || !!busy} onClick={() => void run(item, 'cancel')}>
                                {t('取消')}
                              </button>
                            ) : null}
                            <button className="chip danger-action" disabled={batchBusy || !!busy} onClick={() => void run(item, 'delete')}>
                              {t('删除')}
                            </button>
                            </div>
                            <DownloadExtras task={item} configurePdf={() => setPdfExport(exportUrl(item.source, item.workId, 'pdf', null, item.taskId))} />
                          </details>
                        </div>
                      </li>
                    );
                  })}
                </ul>
              ) : null}
            </section>
          );
        })}
        </div>
      </StateView>
    </>
  );
}
