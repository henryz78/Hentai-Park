import { useEffect, useState, useSyncExternalStore, type RefObject } from 'react';
import type { ApiChapter } from './api.js';
import { t } from './i18n.js';

type Cue = { startTime: number; endTime: number; text: string };
type Track = Pick<ApiChapter, 'chapterId' | 'title' | 'duration'> & { cues?: Cue[] };
type Album = {
  source: string;
  workId: string;
  tracks: Track[];
  joined: boolean;
  fromNavigation?: boolean;
  pending?: { id: string; position: number };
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
  setAlbum({ source, workId, tracks, joined: false });
}

// A deep link or reload lacks the work page's filtered queue. Reuse the
// directory already loaded by ReaderNavigation, without requesting the site.
export function restoreAlbum(source: string, workId: string, chapterId: string,
  items: Array<{chapterId:string; title:string; duration?:number|null; nodeType?:string|null}>) {
  const previous = current({source,workId,chapterId});
  if (previous && !previous.fromNavigation) return;
  const tracks = items.filter(t => !t.nodeType || t.nodeType === 'audio' || t.nodeType === 'video')
    .map(({chapterId,title,duration}) => ({chapterId,title,duration:duration ?? null}));
  if (!tracks.some(t => t.chapterId === chapterId) || tracks.length < 2) return;
  if (previous && previous.tracks.length >= tracks.length &&
      tracks.every((track,i) => previous.tracks[i]?.chapterId === track.chapterId)) return;
  const retained = new Map(previous?.tracks.map(t => [t.chapterId,t]));
  setAlbum({source,workId,fromNavigation:true,joined:previous?.joined ?? false,
    tracks:tracks.map(t=>retained.get(t.chapterId) ?? t)});
}

function current(chapter: Pick<ApiChapter, 'source'|'workId'|'chapterId'>) {
  return album?.source === chapter.source && album.workId === chapter.workId && album.tracks.some(t=>t.chapterId===chapter.chapterId) ? album : undefined;
}

export function consumeJump(source:string, workId:string, chapterId:string) {
  const a = current({source, workId, chapterId});
  if (a?.pending?.id !== chapterId) return;
  const position=a.pending.position;
  a.pending=undefined;
  return position;
}

const clock = (value:number) => Math.floor(value/60)+':'+String(Math.floor(value%60)).padStart(2,'0');

export function VoiceTimeline({reader,media,cues,navigate,token}:{
  reader:ApiChapter; media:RefObject<HTMLMediaElement|null>;cues:Cue[]; navigate:(to:string)=>void; token?:string;
}) {
  const a=useSyncExternalStore(subscribe, () => current(reader), () => undefined);
  const [joined,setJoined]=useState(a?.joined ?? false);
  const [time,setTime]=useState(0);
  const [,refresh]=useState(0);
  const index=a?.tracks.findIndex(t=>t.chapterId===reader.chapterId) ?? -1;
  const track=a?.tracks[index];
  useEffect(()=>{
    if(!track || !cues.length)return;
    track.cues=cues;
    refresh(n=>n+1);
  },[track,cues]);
  useEffect(()=>{
    const el=media.current;
    if(!el||!track||!a)return;
    const sync=()=>{
      if(Number.isFinite(el.duration)&&el.duration>0 && track.duration!==el.duration){
        track.duration=el.duration;
        refresh(n=>n+1);
      }
      setTime(el.currentTime);
    };
    const next=()=>{if(a.joined && a.tracks[index+1])jump(a.tracks[index+1],0);};
    sync();
    el.addEventListener('durationchange',sync);
    el.addEventListener('timeupdate',sync);
    el.addEventListener('ended',next);
    return ()=>{
      el.removeEventListener('durationchange',sync);
      el.removeEventListener('timeupdate',sync);
      el.removeEventListener('ended',next);
    };
  },[a,index,track,media,token,navigate]);
  if(!a||!track||a.tracks.length<2)return null;
  function jump(target:Track,position:number){
    if(!a || a!==album)return;
    if(target===track){
      if(media.current)media.current.currentTime=position;
      return;
    }
    a.pending={id:target.chapterId,position};
    navigate('/watch/'+[reader.source,reader.workId,target.chapterId].map(encodeURIComponent).join('/'));
  }
  let total=0;
  const offsets=a.tracks.map(t=>{const at=total;total+=t.duration??0;return at;});
  const known=a.tracks.every(t=>t.duration && t.duration>0 && Number.isFinite(t.duration));
  const position=offsets[index]+time;
  return <section className="audio-subtitles">
    <label><input type="checkbox" checked={joined} onChange={e=>{a.joined=e.target.checked;setJoined(a.joined);}} /> {t('合并曲目时间轴与字幕')}</label>
    {joined && <>
      {known && <div className="action-row">
        <input type="range" aria-label={t('合并曲目时间轴与字幕')} style={{flex:1,minWidth:100}} min={0} max={total} step={0.1}
          value={position} onChange={e=>{
            const at=Number(e.target.value);
            const target=offsets.filter(n=>n<=at).length-1;
            jump(a.tracks[target],at-offsets[target]);
          }}/>
        <span>{clock(position)} / {clock(total)}</span>
      </div>}
      <div className="voice-cue-list">
        {a.tracks.map((item,i)=><div key={item.chapterId}>
          <button type="button" className={'voice-cue-row '+(i===index?'active':'')} onClick={()=>jump(item,0)}>{item.title}</button>
          {item.cues?.map((cue,j)=><button type="button" key={j} className={'voice-cue-row '+(i===index&&time>=cue.startTime&&time<cue.endTime?'active':'')}
            onClick={()=>jump(item,cue.startTime)}>{clock((known?offsets[i]:0)+cue.startTime)} · {cue.text}</button>)}
        </div>)}
      </div>
    </>}
  </section>;
}
