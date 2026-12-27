import { useEffect, useRef, useState, type RefObject } from 'react';
import { request, type ReaderPayload } from './api.js';
import { t } from './i18n.js';

type Message = { time: number; lane: number; text: string };
export function TimedMessages({reader, media}: {reader:ReaderPayload; media:RefObject<HTMLMediaElement | null>}) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const [failed,setFailed] = useState(false);
  const [retry,setRetry] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    let frame = 0;
    const path = '/api/v1/works/' + [reader.source, reader.workId].map(encodeURIComponent).join('/') +
      '/danmaku?episodeId=' + encodeURIComponent(reader.chapterId);
    void request<{items:Message[]}>(path,{signal:controller.signal}).then(({items}) => {
      if (controller.signal.aborted) return;
      let previous = -1;
      const draw = () => {
        const element = canvas.current, player = media.current;
        if (!element || !player) return;
        frame = requestAnimationFrame(draw);
        const w = element.clientWidth, h = element.clientHeight, now = player.currentTime;
        if (previous === now && element.width === w && element.height === h) return;
        previous = now;
        element.width = w;
        element.height = h;
        const ctx = element.getContext('2d');
        if (!ctx) return;
        ctx.font = 'bold 18px sans-serif';
        ctx.fillStyle = 'white';
        ctx.strokeStyle = 'black';
        ctx.lineWidth = 3;
        let lo = 0, hi = items.length;
        while (lo < hi) {
          const mid = (lo + hi) >>> 1;
          if (items[mid]!.time <= now - 6) lo = mid + 1; else hi = mid;
        }
        for (let i = lo; i < items.length && items[i]!.time <= now; i++) {
          const row = items[i]!, y = 25 + row.lane * 26;
          if (y > h - 16) continue;
          const x = w - (w + ctx.measureText(row.text).width) * (now - row.time) / 6;
          ctx.strokeText(row.text,x,y);
          ctx.fillText(row.text,x,y);
        }
      };
      draw();
    }).catch(() => { if (!controller.signal.aborted) setFailed(true); });
    return () => { controller.abort(); cancelAnimationFrame(frame); };
  }, [reader.source,reader.workId,reader.chapterId,retry,media]);
  if (failed) return <button className="chip" onClick={() => {setFailed(false);setRetry(n => n+1);}}>{t('重试弹幕')}</button>;
  return <canvas ref={canvas} aria-hidden style={{position:'absolute',inset:0,width:'100%',height:'100%',pointerEvents:'none'}} />;
}
