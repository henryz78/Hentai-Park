import {usePreferences} from './preferences.js';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { api, type ApiWork } from './api.js';
import { t } from './i18n.js';
import { NavigationIcon } from './browse-ui.js';
import { StateView, useAsync } from './page-ui.js';
import {useSharedState} from './native.js';
import {workIdentityKey} from '@hentai-park/domain-model';

export default function ShortVideoPage({ source, manifest, navigate, renderReader }: { source: string; manifest: Record<string, unknown>; navigate: (href: string) => void; renderReader: (parts: string[],active:boolean) => ReactNode }) {
  const [clean,setClean]=useState(false);
  const prefs=usePreferences();
  const params = new URLSearchParams(window.location.search);
  const feed = params.get('feed') ?? undefined, link = params.get('link') ?? undefined, filters = params.get('filters') ?? undefined;
  const cursor = params.get('cursor') ?? undefined, requestedWork = params.get('work') ?? undefined;
  const scope = JSON.stringify([source, feed, link, filters]);
  const trail = useRef<Array<{cursor?:string;work?:string}>>([]), priorScope = useRef(scope);
  if (priorScope.current !== scope) { priorScope.current = scope; trail.current = []; }
  const list = useAsync(async signal => ({scope, cursor, page: await api.works({source, feed, link, filters, cursor, limit:24}, signal)}), [scope, cursor], undefined, { cacheKey: 'short-video-list:' + JSON.stringify([scope, cursor]) });
  const page = list.data?.scope === scope && list.data.cursor === cursor ? list.data.page : undefined;
  const listLoading = list.loading || Boolean(list.data && !page);
  const items = page?.items ?? [];
  const workId = requestedWork ?? items[0]?.workId;
  const index = items.findIndex(item => item.workId === workId);
  const href = (work?: string, nextCursor: string | null | undefined = cursor, listMode = false) => {
    const query = new URLSearchParams();
    for (const [key, value] of Object.entries({feed,link,filters,cursor:nextCursor,work,view:listMode?'list':undefined})) if (value !== undefined && value !== null) query.set(key,value);
    return '/source/' + encodeURIComponent(source) + (query.size ? '?' + query.toString() : '');
  };
  const previous = index > 0 ? href(items[index-1]!.workId) : undefined;
  const next = index >= 0 && index + 1 < items.length ? href(items[index+1]!.workId) : undefined;
  const nextCursor = page?.page.nextCursor;
  const surface = useRef<HTMLElement>(null);
  const touch = useRef<{x: number; y: number} | null>(null);
  const wheel = useRef({ at: -Infinity, delta: 0, stepped: false });
  const resumeAfter = useRef<{scope: string; workId?: string} | undefined>(undefined);
  const change = (to: string, ended = false) => {
    const page = surface.current;
    const video = page?.querySelector<HTMLVideoElement>('[data-short-video]:not([hidden]) video');
    const playing = ended || (video && !video.paused && !video.ended);
    resumeAfter.current = page && playing && !document.hidden && !page.closest('[inert]') &&
      !document.querySelector('dialog[open]') &&
      !page.querySelector('[data-short-video]:not([hidden]) .media-settings:not([hidden])')
      ? {scope, workId} : undefined;
    navigate(to);
  };
  const nextPage = (ended = false) => {
    if (!nextCursor) return;
    trail.current.push({cursor, work: items.at(-1)?.workId});
    change(href(undefined, nextCursor), ended);
  };
  const previousPage = () => {
    const prior = trail.current.pop();
    if (prior) change(href(prior.work, prior.cursor ?? null));
  };
  const step = (direction: number, ended = false) => {
    if (listLoading || list.error) return;
    if (direction < 0) {
      if (previous) change(previous);
      else previousPage();
    } else if (next) change(next, ended);
    else nextPage(ended);
  };
  const stepRef = useRef(step);
  stepRef.current = step;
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
  const isInteractive = (target: EventTarget | null) => target instanceof Element && Boolean(target.closest('input,textarea,select,button,a,video,audio,[contenteditable="true"],[role="slider"],[role="dialog"]'));
  const blocksSwipe = (target: EventTarget | null) => target instanceof Element && (Boolean(target.closest('input,textarea,select,button,a,[contenteditable="true"],[role="slider"],[role="dialog"],.media-control-layer,.media-settings')));
  useEffect(() => {
    const key = (event: KeyboardEvent) => { if (event.defaultPrevented || event.repeat || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey || isInteractive(event.target) || !surface.current?.contains(document.activeElement)) return; if (event.key==='ArrowUp' || event.key==='ArrowDown') { event.preventDefault(); stepRef.current(event.key==='ArrowUp' ? -1 : 1); } };
    window.addEventListener('keydown',key); return ()=>window.removeEventListener('keydown',key);
  }, []);
  const follow = (event: React.MouseEvent<HTMLAnchorElement>) => {
    if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
    event.preventDefault();
    const to = event.currentTarget.getAttribute('href')!;
    if (to === previous || to === next) change(to);
    else navigate(to);
  };
  useEffect(() => {
    const page = surface.current;
    if (!page) return;
    // React delegates wheel as passive. Once the picture owns a vertical swipe,
    // the document must stay in place even during the inertial tail.
    const holdPage = (event: WheelEvent) => {
      if (!event.ctrlKey && !event.altKey && !event.metaKey && !event.shiftKey &&
          !document.fullscreenElement && event.target instanceof HTMLVideoElement &&
          Math.abs(event.deltaY) > Math.abs(event.deltaX)) event.preventDefault();
    };
    page.addEventListener('wheel', holdPage, { passive: false });
    return () => page.removeEventListener('wheel', holdPage);
  }, []);
  return <section
    onEndedCapture={event=>{
      if(!(event.target instanceof HTMLVideoElement) || !event.target.closest('[data-short-video]:not([hidden])') ||
         listLoading || list.error || (!next&&!nextCursor) || document.hidden || event.currentTarget.closest('[inert]') ||
         event.currentTarget.querySelector('[data-short-video]:not([hidden]) .media-settings:not([hidden])'))return;
      step(1, true);
    }}
    onWheel={event=>{
      if(event.ctrlKey||event.altKey||event.metaKey||event.shiftKey||blocksSwipe(event.target)||
         document.fullscreenElement||!(event.target instanceof HTMLVideoElement)||Math.abs(event.deltaX)>=Math.abs(event.deltaY))return;
      const now = performance.now();
      const delta = event.deltaY * (event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? innerHeight : 1);
      const gesture = wheel.current;
      if (now - gesture.at > 180 || gesture.delta * delta < 0) {
        gesture.delta = 0;
        gesture.stepped = false;
      }
      gesture.at = now;
      gesture.delta += delta;
      if (gesture.stepped || Math.abs(gesture.delta) < 60) return;
      gesture.stepped = true;
      step(delta > 0 ? 1 : -1);
    }}
    data-clean={clean} ref={surface} className="short-video-page" tabIndex={0} aria-label={t('短视频浏览')} onTouchStart={event=>{if(document.fullscreenElement || event.touches.length!==1 || blocksSwipe(event.target)) {touch.current=null;return;} const point=event.touches[0]!;touch.current={x:point.clientX,y:point.clientY};}} onTouchEnd={event=>{const start=touch.current;touch.current=null;const point=event.changedTouches[0];if(!start || !point || event.touches.length)return;const dy=point.clientY-start.y,dx=point.clientX-start.x;if(Math.abs(dy)>90 && Math.abs(dy)>Math.abs(dx)*2)step(dy<0?1:-1);}} onTouchCancel={()=>{touch.current=null;}}>
    <header className="short-video-header">
      <h1 dir="auto">{String(manifest.name ?? source)}</h1>
      <nav className="action-row" aria-label={t('短视频导航')}>
        <a href={href(workId,cursor,true)} onClick={follow} title={t('列表')}>
          <NavigationIcon name="list" /><span>{t('列表')}</span>
        </a>
        {workId && <a href={'/work/'+[source,workId].map(encodeURIComponent).join('/')} onClick={follow} title={t('作品详情')}>
          <NavigationIcon name="info" /><span>{t('作品详情')}</span>
        </a>}
      </nav>
    </header>
    <StateView loading={listLoading && !requestedWork} error={requestedWork ? undefined : list.error} empty={!items.length && !workId}>
      {prefs.ready && (index >= 0
        ? items.slice(Math.max(0, index - Number(prefs.settings.shortVideoRetainedCount)),
            index + 1 + Number(prefs.settings.shortVideoPreloadCount)).map(item =>
            <ShortVideoSlot key={item.workId} source={source} workId={item.workId} summary={item}
              active={item.workId === workId} renderReader={renderReader} />)
        : workId && !listLoading
          ? <ShortVideoSlot key={workId} source={source} workId={workId} active renderReader={renderReader} />
          : null)}
    </StateView>
    {requestedWork && list.error ? <StateView loading={false} error={list.error} empty={false}>{null}</StateView> : null}
    {!listLoading && (!list.error || requestedWork) ? <nav className="short-video-controls" aria-label={t('切换短视频')}>
      {workId && <button type="button" className="chip short-video-floating-toggle" aria-pressed={clean} onClick={()=>setClean(!clean)}>{t(clean?'带信息':'仅视频')}</button>}
      {previous ? (
        <a className="chip" href={previous} onClick={follow}><StepLabel previous label={t('上一条')} /></a>
      ) : trail.current.length ? (
        <button className="chip" disabled={Boolean(list.error)} onClick={previousPage}><StepLabel previous label={t('上一页')} /></button>
      ) : (
        <button className="chip" disabled><StepLabel previous label={t('上一条')} /></button>
      )}
      <span role="status">{index >= 0 ? <bdi dir="ltr">{index + 1} / {items.length}</bdi> : t('单条播放')}</span>
      {next ? (
        <a className="chip" href={next} onClick={follow}><StepLabel label={t('下一条')} /></a>
      ) : nextCursor ? (
        <button className="chip" onClick={() => nextPage()}><StepLabel label={t('加载下一页')} /></button>
      ) : (
        <button className="chip" disabled><StepLabel label={t(list.error ? '下一条' : '已到末尾')} /></button>
      )}
    </nav> : null}
  </section>;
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
