import { PlaybackSession } from './playback-session.js';
import type { useSourceFeed } from './source-feed.js';
import { useVerticalPlayback } from './vertical-playback.js';
import {usePreferences} from './preferences.js';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { api, type ApiWork } from './api.js';
import { t } from './i18n.js';
import { NavigationIcon } from './browse-ui.js';
import { StateView, useAsync } from './page-ui.js';
import {useSharedState} from './native.js';
import {workIdentityKey} from '@hentai-park/domain-model';

export default function ShortVideoPage({ source, manifest, items, collection, navigate, renderReader }: {
  source: string;
  manifest: Record<string, unknown>;
  items: ApiWork[];
  collection: ReturnType<typeof useSourceFeed>;
  navigate: (href: string, replace?: boolean) => void;
  renderReader: (parts: string[], active: boolean) => ReactNode;
}) {
  const [clean,setClean]=useState(false);
  const prefs=usePreferences();
  const params = new URLSearchParams(window.location.search);
  const requestedWork = params.get('work') ?? undefined;
  const scope = source;
  const listLoading = collection.loading;
  const workId = requestedWork ?? items[0]?.workId;
  const index = items.findIndex(item => item.workId === workId);
  const href = (work?: string, listMode = false) => {
    const query = new URLSearchParams(params);
    if (listMode) query.set('view', 'list');
    else query.delete('view');
    if (work) {
      query.set('work', work);
      const page = collection.data?.cardPages.get(JSON.stringify([source, work]));
      const cursor = page && collection.data?.pageCursors.get(page);
      if (cursor) query.set('cursor', cursor);
      else query.delete('cursor');
    }
    return '/source/' + encodeURIComponent(source) + (query.size ? '?' + query : '');
  };
  const previous = index > 0 ? href(items[index-1]!.workId) : undefined;
  const next = index >= 0 && index + 1 < items.length ? href(items[index+1]!.workId) : undefined;
  const nextCursor = collection.cursor;
  const pending = useRef<{origin?: string; ended: boolean; attempts: number} | undefined>(undefined);
  const [autoplay, setAutoplay] = useState(false);
  const resumeAfter = useRef<{scope: string; workId?: string} | undefined>(requestedWork ? {scope} : undefined);
  const change = (to: string, ended = false) => {
    pending.current = undefined;
    const page = surface.current;
    const video = page?.querySelector<HTMLVideoElement>('[data-short-video]:not([hidden]) video');
    const playing = ended || (video && !video.paused && !video.ended);
    resumeAfter.current = page && playing && !document.hidden && !page.closest('[inert]') &&
      !document.querySelector('dialog[open]') &&
      !page.querySelector('[data-short-video]:not([hidden]) .media-settings:not([hidden])')
      ? {scope, workId} : undefined;
    navigate(to, true);
  };
  const nextPage = (ended = false) => {
    if (!nextCursor || pending.current) return;
    pending.current = {origin:workId, ended, attempts:1};
    void collection.loadMore();
  };
  useEffect(() => {
    const request = pending.current;
    if (!request || collection.loadingMore) return;
    if (request.origin !== workId || collection.moreError) pending.current = undefined;
    else if (next) change(next, request.ended);
    else if (nextCursor && request.attempts++ < 4) void collection.loadMore();
    else pending.current = undefined;
  }, [workId, next, nextCursor, collection.loadingMore, collection.moreError]);
  const step = (direction: number, ended = false) => {
    if (listLoading || collection.error) return;
    if (direction < 0) {
      pending.current = undefined;
      if (previous) change(previous);
    } else if (next) change(next, ended);
    else nextPage(ended);
  };
  const surface = useVerticalPlayback(true, (direction, _video, ended) => step(direction, ended), !autoplay);
  useEffect(() => {
    const page = surface.current;
    if (!page || !workId) return;
    page.focus({preventScroll: true});
    if (resumeAfter.current?.scope !== scope) resumeAfter.current = undefined;
    if (!resumeAfter.current || resumeAfter.current.workId === workId) return;
    const resume = () => {
      const video = page.querySelector<HTMLVideoElement>('[data-short-video]:not([hidden]) video');
      if (!video?.readyState || !resumeAfter.current) return;
      resumeAfter.current = undefined;
      if (!document.hidden && !page.closest('[inert]') && !document.querySelector('dialog[open]') &&
          !page.querySelector('[data-short-video]:not([hidden]) .media-settings:not([hidden])'))
        void video.play().catch(() => {}); // A browser policy denial leaves manual playback available.
    };
    page.addEventListener('loadedmetadata', resume, true);
    resume();
    return () => page.removeEventListener('loadedmetadata', resume, true);
  }, [scope, workId]);
  const follow = (event: React.MouseEvent<HTMLAnchorElement>) => {
    if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
    event.preventDefault();
    const to = event.currentTarget.getAttribute('href')!;
    if (to === previous || to === next) change(to);
    else navigate(to);
  };
  return <PlaybackSession key={source}><section data-vertical-playback data-clean={clean} ref={surface} className="short-video-page"
    tabIndex={0} aria-label={t('短视频浏览')}>
    <header className="short-video-header">
      <h1 dir="auto">{String(manifest.name ?? source)}</h1>
      <nav className="action-row" aria-label={t('短视频导航')}>
        <label><input type="checkbox" checked={autoplay} onChange={e => setAutoplay(e.currentTarget.checked)} />{t('自动连播')}</label>
        <a href={href(workId,true)} onClick={follow} title={t('列表')}>
          <NavigationIcon name="list" /><span>{t('列表')}</span>
        </a>
        {workId && <a href={'/work/'+[source,workId].map(encodeURIComponent).join('/')} onClick={follow} title={t('作品详情')}>
          <NavigationIcon name="info" /><span>{t('作品详情')}</span>
        </a>}
      </nav>
    </header>
    <StateView loading={listLoading && !requestedWork} error={requestedWork ? undefined : collection.error} empty={!items.length && !workId}>
      {prefs.ready && (index >= 0
        ? items.slice(Math.max(0, index - Number(prefs.settings.shortVideoRetainedCount)),
            index + 1 + (prefs.settings.dataSavingMode === 'off' ? Number(prefs.settings.shortVideoPreloadCount) : 0)).map(item =>
            <ShortVideoSlot key={item.workId} source={source} workId={item.workId} summary={item}
              active={item.workId === workId} renderReader={renderReader} />)
        : workId && !listLoading
          ? <ShortVideoSlot key={workId} source={source} workId={workId} active renderReader={renderReader} />
          : null)}
    </StateView>
    {requestedWork && collection.error ? <StateView loading={false} error={collection.error} empty={false}>{null}</StateView> : null}
    {collection.moreError ? <StateView loading={false} error={collection.moreError} empty={false}>{null}</StateView> : null}
    {!listLoading && (!collection.error || requestedWork) ? <nav className="short-video-controls" aria-label={t('切换短视频')}>
      {workId && <button type="button" className="chip short-video-floating-toggle" aria-pressed={clean} onClick={()=>setClean(!clean)}>{t(clean?'带信息':'仅视频')}</button>}
      {previous ? (
        <a className="chip" href={previous} onClick={follow}><StepLabel previous label={t('上一条')} /></a>
      ) : (
        <button className="chip" disabled><StepLabel previous label={t('上一条')} /></button>
      )}
      <span role="status">{index >= 0 ? <bdi dir="ltr">{index + 1} / {items.length}</bdi> : t('单条播放')}</span>
      {next ? (
        <a className="chip" href={next} onClick={follow}><StepLabel label={t('下一条')} /></a>
      ) : nextCursor ? (
        <button className="chip" disabled={collection.loadingMore} onClick={() => nextPage()}><StepLabel label={t('加载下一页')} /></button>
      ) : (
        <button className="chip" disabled><StepLabel label={t(collection.error ? '下一条' : '已到末尾')} /></button>
      )}
    </nav> : null}
  </section></PlaybackSession>;
}

function StepLabel({ previous = false, label }: { previous?: boolean; label: string }) {
  return <>
    <NavigationIcon name={previous ? 'up' : 'down'} />
    <span className="short-step-label">{label}</span>
  </>;
}

function ShortVideoSlot({source, workId, summary, active, renderReader}: {
  source: string;
  workId: string;
  summary?: ApiWork;
  active: boolean;
  renderReader: (parts: string[], active: boolean) => ReactNode;
}) {
 const content = useAsync(async signal => {
   const work = summary ?? await api.shortVideoSummary(source, workId, signal);
   if (work.capabilities.metadataOnly) return undefined;
   return {work, chapter: {chapterId: '_', title: work.title}};
 }, [source, workId, summary]);
 const shared=useSharedState(),entry=shared.collections[workIdentityKey({source,id:workId})];const [busy,setBusy]=useState(false),[notice,setNotice]=useState('');
 const saveFavorite=async()=>{if(!content.data||busy)return;setBusy(true);setNotice('');try{await api.setLibrary({source,workId,favorite:!entry?.favorite,version:entry?.version??0});window.dispatchEvent(new Event('hp:invalidate'));}catch(error){setNotice(error instanceof Error?error.message:t('操作未完成，请重试。'));}finally{setBusy(false);}}; const download=async()=>{if(!content.data||busy)return;setBusy(true);setNotice('');try{await api.createDownload({source,workId,chapterId:content.data.chapter.chapterId,variant:'original'});window.dispatchEvent(new Event('hp:invalidate'));setNotice(t('已加入下载队列'));}catch(error){setNotice(error instanceof Error?error.message:t('操作未完成，请重试。'));}finally{setBusy(false);}};
 return <div hidden={!active} data-short-video={workId} aria-hidden={!active}><StateView loading={content.loading} error={content.error} empty={false}>{content.data&&(active||content.data.work.capabilities.videos)?<div className="short-video-stage"><header className="short-video-overlay"><h2>{content.data.work.title}</h2>{[content.data.work.subtitle, content.data.chapter.title].filter((text, i, all) => text?.trim() && text.trim() !== content.data!.work.title.trim() && all.indexOf(text) === i).map(text => <p key={text}>{text}</p>)}<div className="action-row"><button className="chip" disabled={busy||!shared.collectionsReady} aria-pressed={entry?.favorite===true} onClick={()=>void saveFavorite()}>{t(entry?.favorite?'已收藏':'收藏')}</button>{content.data.work.capabilities.videos?<button className="chip" disabled={busy} onClick={()=>void download()}>{t('下载')}</button>:null}</div>{notice?<p role="status">{notice}</p>:null}</header>{renderReader([source,workId,content.data.chapter.chapterId].map(encodeURIComponent),active)}</div>:null}</StateView></div>;
}
