import { useSharedState } from './native.js';
import { usePreferences } from './preferences.js';
import { playbackTime as clock, timelineStyle, useSeekPreview } from './seek-preview.js';
import { useEffect, useState, useSyncExternalStore, type RefObject } from 'react';
import type { ApiChapter } from './api.js';
import { t } from './i18n.js';

type Cue = { startTime: number; endTime: number; text: string };
type Track = Pick<ApiChapter, 'chapterId' | 'title' | 'duration'> & { cues?: Cue[]; taskId?:string };
type Album = {
  source: string;
  workId: string;
  tracks: Track[];
  joined: boolean;
  fromNavigation?: boolean;
  offline?: boolean;
  auto: boolean;
  pending?: { id: string; position: number; paused: boolean };
};

// This is playback state only. Never persist authorizations or subtitle text.
let album: Album | undefined;
const listeners = new Set<() => void>();
function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}
function setAlbum(value?: Album) {
  album = value;
  listeners.forEach(notify => notify());
}
if (typeof window !== 'undefined') {
  const clearAlbum = () => setAlbum();
  window.addEventListener('hp:session-rotated', clearAlbum);
  window.addEventListener('pagehide', clearAlbum);
}

export function selectAlbum(source: string, workId: string, items: ApiChapter[]) {
  const tracks = items
    .filter((c) => !c.nodeType || c.nodeType === 'audio' || c.nodeType === 'video')
    .map(({ chapterId, title, duration }) => ({ chapterId, title, duration }));
  setAlbum({ source, workId, tracks, joined: false, auto:true });
}

// A deep link or reload lacks the work page's filtered queue. Reuse the
// directory already loaded by ReaderNavigation, without requesting the site.
export function restoreAlbum(source: string, workId: string, chapterId: string,
  items: Array<{chapterId:string; title:string; duration?:number|null; nodeType?:string|null;taskId?:string}>,offline=false) {
  const prior = current({source,workId,chapterId});
  const previous = !!prior?.offline === offline ? prior : undefined;
  if (previous && !previous.fromNavigation) return;
  const tracks = items.filter(t => (!offline || t.taskId) && (!t.nodeType || t.nodeType === 'audio' || t.nodeType === 'video'))
    .map(({chapterId,title,duration,taskId}) => ({chapterId,title,duration:duration ?? null,taskId}));
  if (!tracks.some(t => t.chapterId === chapterId) ) { if (prior) setAlbum(); return; }
  if (previous && previous.tracks.length >= tracks.length &&
      tracks.every((track,i) => previous.tracks[i]?.chapterId === track.chapterId && previous.tracks[i]?.taskId === track.taskId)) return;
  const retained = new Map(previous?.tracks.map(t => [t.chapterId,t]));
  setAlbum({source,workId,fromNavigation:true,offline,pending:previous?.pending,auto:previous?.auto ?? true,joined:previous?.joined ?? false,
    tracks:tracks.map(t=>({...t,...retained.get(t.chapterId),taskId:t.taskId}))});
}

function current(chapter: Pick<ApiChapter, 'source'|'workId'|'chapterId'>) {
  return album?.source === chapter.source && album.workId === chapter.workId && album.tracks.some(t=>t.chapterId===chapter.chapterId) ? album : undefined;
}

export function consumeJump(source:string, workId:string, chapterId:string, offline=false) {
  const a = current({source, workId, chapterId});
  if (!!a?.offline !== offline || a?.pending?.id !== chapterId) return;
  const position=a.pending;
  setAlbum({...a,pending:undefined});
  return position;
}


export function CueTimeline({ cueList, activeCueIdx, seek }: {
  cueList: Cue[]; activeCueIdx: number; seek: (time: number) => void;
}) {
  return (
    <details>
      <summary>
        {t('字幕时间轴')} ({cueList.length})
      </summary>
      <div className="voice-cue-list">
        {cueList.map((cue, i) => (
          <button
            key={i}
            type="button"
            aria-current={i === activeCueIdx ? 'true' : undefined}
            className={`voice-cue-row ${i === activeCueIdx ? 'active' : ''}`}
            onClick={() => {
              seek(cue.startTime);
            }}
          >
            <small style={{ fontVariantNumeric: 'tabular-nums' }}>
              {Math.floor(cue.startTime / 60)}:{String(Math.floor(cue.startTime % 60)).padStart(2, '0')}
            </small>
            <span>{cue.text}</span>
          </button>
        ))}
      </div>
    </details>
  );
}

export function VoiceTimeline({reader,media,cues,navigate,token,offline=false}:{
  offline?:boolean;
  reader:ApiChapter; media:RefObject<HTMLMediaElement|null>;cues:Cue[]; navigate:(to:string)=>void; token?:string;
}) {
  const a=useSyncExternalStore(subscribe, () => !!album?.offline === offline ? current(reader) : undefined, () => undefined);
  const shared = useSharedState();
  const prefs = usePreferences();
  const background = !shared.incognito && prefs.settings.voiceBackgroundPlayback === true;
  const joined = a?.joined ?? false;
  const [time,setTime]=useState(0);
  const index=a?.tracks.findIndex(t=>t.chapterId===reader.chapterId) ?? -1;
  const track=a?.tracks[index];
  const { preview, handlers } = useSeekPreview(track, value => {
    if (!a || !known) return;
    const target = offsets.findLastIndex(offset => offset <= value);
    if (target >= 0) jump(a.tracks[target], value - offsets[target], media.current?.paused ?? true);
  });
  useEffect(()=>{
    if (!track || (!cues.length && !track.cues?.length) || track.cues === cues || a !== album || !a) return;
    if (track.cues?.length === cues.length && track.cues.every((c,i) =>
        c.startTime===cues[i]!.startTime && c.endTime===cues[i]!.endTime && c.text===cues[i]!.text)) return;
    setAlbum({...a, tracks:a.tracks.map(t => t === track ? {...t, cues} : t)});
  },[a,track,cues]);
  useEffect(()=>{
    const el=media.current;
    if(!el||!track||!a)return;
    const sync=()=>{
      if(a===album && Number.isFinite(el.duration) && el.duration>0 && track.duration!==el.duration){
        setAlbum({...a,tracks:a.tracks.map(t=>t===track ? {...t,duration:el.duration} : t)});
      }
      setTime(el.currentTime);
    };
    const next = () => {
      if (!a.auto || (document.hidden && !background) || el.closest('[hidden],[inert]') ||
          document.querySelector('dialog[open]')) return;
      if (a.tracks[index+1]) jump(a.tracks[index+1],0);
    };
    sync();
    el.addEventListener('durationchange',sync);
    el.addEventListener('timeupdate',sync);
    el.addEventListener('ended',next);
    return ()=>{
      el.removeEventListener('durationchange',sync);
      el.removeEventListener('timeupdate',sync);
      el.removeEventListener('ended',next);
    };
  },[a,index,track,media,token,navigate,background]);
  if(!a||!track||a.tracks.length<2)return null;
  function jump(target:Track,position:number,paused=false){
    if(!a || a!==album)return;
    if(target===track){
      if(media.current)media.current.currentTime=position;
      return;
    }
    setAlbum({...a,pending:{id:target.chapterId,position,paused}});
    navigate(a.offline ? '/offline/'+encodeURIComponent(target.taskId!) : '/watch/'+[reader.source,reader.workId,target.chapterId].map(encodeURIComponent).join('/'));
  }
  let total=0;
  const offsets=a.tracks.map(t=>{const at=total;total+=t.duration??0;return at;});
  const known=a.tracks.every(t=>t.duration && t.duration>0 && Number.isFinite(t.duration));
  const position=offsets[index]+time;
  return <section className="audio-subtitles">
    <div className="voice-timeline-heading">
      <strong>{t('播放列表')}</strong>
      <label><input type="checkbox" checked={a.auto} onChange={e=>{if(a===album)setAlbum({...a,auto:e.target.checked});}} /> {t('自动连播')}</label>
      <label><input type="checkbox" checked={joined} onChange={e=>{if(a===album)setAlbum({...a,joined:e.target.checked});}} /> {t('合并曲目时间轴与字幕')}</label>
    </div>
    {!joined && <div className="voice-track-list" role="list" aria-label={t('播放列表')}>
      {a.tracks.map((item,i)=><div key={item.chapterId} role="listitem">
        <button
          type="button"
          aria-current={i===index?'true':undefined}
          className={'voice-track-row '+(i===index?'active':'')}
          onClick={()=>jump(item,0,media.current?.paused ?? true)}
        >
          <span className="voice-track-number" aria-hidden="true">{String(i+1).padStart(2,'0')}</span>
          <strong>{item.title}</strong>
          {item.duration && item.duration > 0 ? <time dir="ltr">{clock(item.duration)}</time> : null}
        </button>
      </div>)}
    </div>}
    {joined && <>
      {known && <div className="media-progress joined-progress">
        <input type="range" aria-label={t('整部播放位置')} style={timelineStyle(preview ?? position, total)}
          aria-valuetext={clock(preview ?? position) + ' / ' + clock(total)} min={0} max={total} step={0.1}
          value={preview ?? position}
          dir="ltr" {...handlers}/>
        <span dir="ltr">{clock(preview ?? position)} / {clock(total)}</span>
      </div>}
      <div className="voice-cue-list">
        {a.tracks.map((item,i)=><div key={item.chapterId}>
          <button type="button" className={'voice-track-row '+(i===index?'active':'')} aria-current={i===index?'true':undefined} onClick={()=>jump(item,0,media.current?.paused ?? true)}>
            <span className="voice-track-number" aria-hidden="true">{String(i+1).padStart(2,'0')}</span>
            <strong>{item.title}</strong>
            {item.duration && item.duration > 0 ? <time dir="ltr">{clock(item.duration)}</time> : null}
          </button>
          {item.cues?.map((cue,j)=><button type="button" key={j} className={'voice-cue-row '+(i===index&&time>=cue.startTime&&time<cue.endTime?'active':'')}
            onClick={()=>jump(item,cue.startTime,media.current?.paused ?? true)}>{clock((known?offsets[i]:0)+cue.startTime)} · {cue.text}</button>)}
        </div>)}
      </div>
    </>}
  </section>;
}
