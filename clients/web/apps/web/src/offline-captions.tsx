import { CueTimeline } from './voice-timeline.js';
import {useEffect, useState} from 'react';
import type {OfflineContent} from './api.js';
import {t} from './i18n.js';

type Cue = {startTime:number; endTime:number; text:string};
const maxBytes = 2 * 1024 * 1024;

// Convert the two plain text download formats to a local WebVTT track.
// Native text tracks handle timing, overlaps and video caption rendering.
function subtitles(source:string) {
  const text = source.replace(/^\uFEFF/,'').replace(/\r\n?/g,'\n');
  if (/^WEBVTT(?:\s|$)/.test(text)) return text;
  if (text.includes('-->')) return 'WEBVTT\n\n' + text.replace(/(\d\d:\d\d:\d\d),(\d{3})/g,'$1.$2');
  let size=0;
  const lines: Array<{at:number;body:string}> = [];
  for (const line of text.split('\n')) {
    const body = line.replace(/^(?:\[\d+:\d+(?:\.\d+)?\])+/,'').trim();
    if (!body) continue;
    for (const match of line.matchAll(/\[(\d{1,4}):(\d{1,2}(?:\.\d{1,3})?)\]/g)) {
      lines.push({at:Math.round((Number(match[1])*60+Number(match[2]))*1000),body});
      size += body.length;
      if (size > maxBytes || lines.length>20000) throw Error();
    }
  }
  if (!lines.length) throw Error();
  lines.sort((a,b)=>a.at-b.at);
  const stamp = (ms:number) => {
    const pad = (n:number) => String(Math.floor(n)).padStart(2,'0');
    return pad(ms/3600000)+':'+pad(ms/60000%60)+':'+pad(ms/1000%60)+'.'+String(ms%1000).padStart(3,'0');
  };
  return 'WEBVTT\n\n'+lines.map(({at,body},index)=>{
    const end = lines[index+1]?.at ?? at+5000;
    return stamp(at)+' --> '+stamp(Math.max(at+1,end))+'\n'+body.replaceAll('&','&amp;').replaceAll('<','&lt;');
  }).join('\n\n');
}

export function OfflineCaptions({files, media, cues, onCues}:{
  cues: Cue[];
  files: OfflineContent['files']; media: HTMLMediaElement; onCues: (cues:Cue[])=>void;
}) {
  const tracks = files.filter(file=>file.kind==='subtitle');
  const [selected,select] = useState(0);
  const [attempt,retry] = useState(0);
  const [error,setError] = useState(false);
  const [active,setActive] = useState(-1);
  const file = tracks[selected];
  useEffect(()=>{
    setError(false);
    setActive(-1);
    onCues([]);
    if (!file) return;
    const controller = new AbortController();
    const track = document.createElement('track');
    let blob = '';
    // Chromium can leave activeCues empty until the first play or seek.
    let loaded: Cue[] = [];
    const sync = () => {
      const time = media.currentTime;
      setActive(loaded.findLastIndex(cue => cue.startTime <= time && time < cue.endTime));
    };
    const load = async () => {
      const url = new URL(file.url,location.href);
      if (url.origin!==location.origin || !url.pathname.startsWith('/api/v1/offline/')) throw Error();
      const response = await fetch(url,{signal:controller.signal,redirect:'error'});
      if (!response.ok || Number(response.headers.get('content-length'))>maxBytes) throw Error();
      const reader = response.body?.getReader();
      if (!reader) throw Error();
      let bytes = 0;
      const decoder = new TextDecoder();
      const parts:string[] = [];
      for (;;) {
        const {done,value} = await reader.read();
        if (done) break;
        bytes += value.byteLength;
        if (bytes>maxBytes) { await reader.cancel(); throw Error(); }
        parts.push(decoder.decode(value,{stream:true}));
      }
      controller.signal.throwIfAborted();
      parts.push(decoder.decode());
      blob = URL.createObjectURL(new Blob([subtitles(parts.join(''))],{type:'text/vtt'}));
      track.kind = 'subtitles';
      track.label = file.label || file.name || t('字幕轨道') + ' ' + (selected+1);
      track.onload = () => {
        loaded = Array.from(track.track.cues ?? [],cue=>({
          startTime:cue.startTime,endTime:cue.endTime,text:(cue as VTTCue).text
        }));
        onCues(loaded);
        sync();
      };
      track.onerror = () => setError(true);
      track.src = blob;
      media.appendChild(track);
      track.track.mode = media instanceof HTMLAudioElement ? 'hidden' : 'showing';
      track.track.addEventListener('cuechange',sync);
      media.addEventListener('seeked',sync);
      media.addEventListener('loadeddata',sync);
    };
    void load().catch(()=>{if (!controller.signal.aborted) setError(true);});
    return ()=>{
      controller.abort();
      track.onload = track.onerror = null;
      track.track.removeEventListener('cuechange',sync);
      media.removeEventListener('seeked',sync);
      media.removeEventListener('loadeddata',sync);
      track.remove();
      if (blob) URL.revokeObjectURL(blob);
    };
  },[file,media,selected,attempt,onCues]);
  if (!tracks.length) return null;
  return <section className="audio-subtitles">
    <label>{t('字幕轨道')}<select value={selected} onChange={event=>select(Number(event.target.value))}>
      <option value={-1}>{t('关闭')}</option>
      {tracks.map((track,i)=><option key={track.id} value={i}>{track.label || track.name || String(i+1)}</option>)}
    </select></label>
    {error ? <button className="chip" onClick={()=>retry(n=>n+1)}>{t('重新加载字幕')}</button> :
      file && media instanceof HTMLAudioElement && <>
        <p>{cues[active]?.text || t('当前时间没有字幕')}</p>
        {cues.length > 0 && <CueTimeline cueList={cues} activeCueIdx={active}
          seek={time => { media.currentTime = time; }} />}
      </>}
  </section>;
}
