import { PlaybackSession, useSessionSound } from '../playback-session.js';
import { useVerticalPlayback } from '../vertical-playback.js';
import { MediaSurface } from '../media-surface.js';
import { useCallback, useEffect, useRef, useState } from 'react';
import { mediaUrl, type MediaTokenRequest } from '../api.js';
import { CoverImage } from '../cover-image.js';
import { t } from '../i18n.js';
import { loadHls } from '../load-hls.js';
import { useMediaGrant } from '../media-grant.js';
import { useBackDismissable } from '../native.js';

export type LightboxMediaItem = {
  id: string;
  format?: string;
  caption?: string;
} & ({ type: 'image' | 'video'; authorization: MediaTokenRequest } | { type: 'image'; url: string } | {type:'video';render:()=>React.ReactNode});

function LightboxVideo({ authorization, format }: { authorization: MediaTokenRequest; format?: string }) {
  const videoRef = useRef<HTMLVideoElement>(null);
  const [media,setMedia] = useState<HTMLVideoElement|null>(null);
  const attach = useCallback((video:HTMLVideoElement|null)=>{videoRef.current=video;setMedia(video);},[]);
  useSessionSound(media,true);
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(0);
  const grant = useMediaGrant(authorization, attempt);

  useEffect(() => {
    const video = videoRef.current;
    if (!video || !grant.token) return;
    let dispose: (() => void) | undefined;
    let live = true;
    setError('');
    const url = mediaUrl(grant.token);
    if (format === 'hls' && video.canPlayType('application/vnd.apple.mpegurl') !== 'probably') {
      void loadHls()
        .then(({ attachHls }) => {
          if (live && videoRef.current) dispose = attachHls(videoRef.current, url, setError);
        })
        .catch((err) => {
          if (live) setError(err instanceof Error ? err.message : t('视频加载失败，请重取授权。'));
        });
    } else {
      video.src = url;
    }
    return () => {
      live = false;
      dispose?.();
      video.pause();
      video.removeAttribute('src');
      video.load();
    };
  }, [grant.token, format]);

  return (
    <div>
      {error || grant.error ? (
        <div className="action-row" role="alert">
          <span>{error || grant.error}</span>
          <button type="button" className="chip" onClick={() => setAttempt((n) => n + 1)}>
            {t('重试播放')}
          </button>
        </div>
      ) : null}
      <MediaSurface><video ref={attach} controls autoPlay playsInline preload="metadata" aria-label={t('视频播放器')} /></MediaSurface>
    </div>
  );
}

/**
 * Fullscreen unified media lightbox supporting mixed images & videos in one continuous stream,
 * with pinch/Ctrl+wheel/double-tap zoom, pan, swipe prev/next, and mobile back-gesture dismissal.
 */
export function MediaLightboxModal({
  open,
  title,
  items,
  index,
  onIndexChange,
  onClose,
}: {
  open: boolean;
  title?: string;
  items: LightboxMediaItem[];
  index: number;
  onIndexChange: (next: number) => void;
  onClose: () => void;
}) {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const [zoom, setZoom] = useState(1);
  const [pan, setPan] = useState({ x: 0, y: 0 });
  const dragRef = useRef<{ x: number; y: number; panX: number; panY: number } | null>(null);
  const pinchRef = useRef<{ dist: number; zoom: number } | null>(null);
  const swipeRef = useRef<{ x: number; y: number } | null>(null);
  const lastTapRef = useRef<{ at: number; x: number; y: number } | null>(null);
  const [auto, setAuto] = useState(false);
  const video = open && items[index]?.type === 'video' && items.filter(item=>item.type==='video').length > 1;
  const stage = useVerticalPlayback(video, direction => {
    // Vertical gestures stay within videos. The gallery arrows retain document order.
    for (let next=index+direction; next>=0 && next<items.length; next+=direction) {
      if (items[next]?.type === 'video') { onIndexChange(next); return; }
    }
  }, !auto);
  const limitPan = useCallback((point: { x: number; y: number }, scale: number) => {
    const viewport = stage.current;
    const image = viewport?.querySelector('img');
    if (!image || !viewport || scale <= 1) return { x: 0, y: 0 };
    const dx = Math.max(0, (image.clientWidth * scale - viewport.clientWidth) / 2);
    const dy = Math.max(0, (image.clientHeight * scale - viewport.clientHeight) / 2);
    return { x: Math.max(-dx, Math.min(dx, point.x)), y: Math.max(-dy, Math.min(dy, point.y)) };
  }, []);
  const changeZoom = (scale: number) => {
    const value = Math.max(1, Math.min(4, scale));
    setZoom(value);
    setPan(point => limitPan(point, value));
  };
  useEffect(() => {
    const viewport = stage.current;
    if (!viewport || zoom <= 1) return;
    const observer = new ResizeObserver(() => setPan(point => limitPan(point, zoom)));
    observer.observe(viewport);
    return () => observer.disconnect();
  }, [zoom, limitPan, open]);

  useBackDismissable(open, onClose);

  const resetTransform = useCallback(() => {
    lastTapRef.current = null;
    pinchRef.current = dragRef.current = swipeRef.current = null;
    setZoom(1);
    setPan({ x: 0, y: 0 });
  }, []);

  useEffect(() => {
    resetTransform();
    // An image-only control can disappear when the next item is a video.
    if (open && dialogRef.current?.open && document.activeElement === document.body) {
      dialogRef.current.querySelector<HTMLButtonElement>('.lightbox-close')?.focus({ preventScroll: true });
    }
  }, [index, open, resetTransform]);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open && !dialog.open) {
      try {
        dialog.showModal();
      } catch {
        dialog.setAttribute('open', '');
      }
    } else if (!open && dialog.open) {
      dialog.close();
    }
  }, [open]);

  const step = useCallback(
    (delta: number) => {
      const next = index + delta;
      if (next >= 0 && next < items.length) onIndexChange(next);
    },
    [index, items.length, onIndexChange],
  );

  const stepAcross = (direction: 1 | -1) => {
    const dialog = dialogRef.current;
    step(dialog && getComputedStyle(dialog).direction === 'rtl' ? -direction : direction);
  };

  if (!open || !items.length) return null;
  const current = items[Math.max(0, Math.min(items.length - 1, index))]!;

  return (
    <PlaybackSession><dialog
      ref={dialogRef}
      className="media-lightbox"
      aria-label={title || t('图片预览')}
      onClose={onClose}
      onKeyDown={(e) => {
        if (e.defaultPrevented || e.altKey || e.ctrlKey || e.metaKey || e.shiftKey ||
          (e.target instanceof Element && e.target.closest('.media-surface,input,select,textarea'))) return;
        if (e.key === 'ArrowLeft') {
          e.preventDefault();
          stepAcross(-1);
        } else if (e.key === 'ArrowRight') {
          e.preventDefault();
          stepAcross(1);
        }
      }}
    >
      <header className="media-lightbox-bar">
        <strong title={title}>{title}</strong>
        <span className="lightbox-count" aria-live="polite"><bdi dir="ltr">{index + 1} / {items.length}</bdi></span>
        <div className="action-row" style={{ margin: 0 }}>
          {video && items.filter(item=>item.type==='video').length > 1 &&
            <label><input type="checkbox" checked={auto} onChange={event=>setAuto(event.target.checked)} />{t('自动连播')}</label>}
          {current.type === 'image' ? (
            <>
              <button
                type="button"
                className="chip"
                aria-label={t('缩小')} aria-disabled={zoom <= 1}
                onClick={() => changeZoom(zoom - .5)}
              >
                −
              </button>
              <span>{Math.round(zoom * 100)}%</span>
              <button
                type="button"
                className="chip"
                aria-label={t('放大')} aria-disabled={zoom >= 4}
                onClick={() => changeZoom(zoom + .5)}
              >
                +
              </button>
            </>
          ) : null}
          <button type="button" className="chip lightbox-close" onClick={onClose} aria-label={t('关闭')} title={t('关闭')}>
            <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" aria-hidden="true"><path d="m6 6 12 12M18 6 6 18" /></svg>
          </button>
        </div>
      </header>

      <div
        className="media-lightbox-stage" data-vertical-playback={video || undefined} ref={stage as React.RefObject<HTMLDivElement | null>}
        onWheel={(e) => {
          if (current.type !== 'image') return;
          if (e.ctrlKey || zoom > 1) {
            e.preventDefault();
            const next = Math.max(1, Math.min(4, zoom * (e.deltaY < 0 ? 1.15 : 0.87)));
            changeZoom(next);
          }
        }}
        onPointerDown={(e) => {
          if (current.type !== 'image') return;
          if (!e.isPrimary || e.button !== 0) return;
          if (e.pointerType === 'mouse') e.preventDefault();
          const now = Date.now();
          const last = lastTapRef.current;
          if (last && now - last.at < 280 && Math.hypot(e.clientX - last.x, e.clientY - last.y) < 28) {
            changeZoom(zoom > 1 ? 1 : 2.5);
            lastTapRef.current = null;
            return;
          }
          lastTapRef.current = { at: now, x: e.clientX, y: e.clientY };
          if (zoom > 1) {
            e.currentTarget.setPointerCapture(e.pointerId);
            dragRef.current = { x: e.clientX, y: e.clientY, panX: pan.x, panY: pan.y };
          }
        }}
        onPointerMove={(e) => {
          if (dragRef.current && !pinchRef.current && zoom > 1) {
            setPan(limitPan({
              x: dragRef.current.panX + (e.clientX - dragRef.current.x),
              y: dragRef.current.panY + (e.clientY - dragRef.current.y),
            }, zoom));
          }
        }}
        onPointerCancel={() => { dragRef.current = lastTapRef.current = null; }}
        onDragStart={event => { if (current.type === 'image') event.preventDefault(); }}
        onPointerUp={() => {
          dragRef.current = null;
        }}
        onTouchCancel={() => { swipeRef.current = null; pinchRef.current = null; }}
        onTouchStart={(e) => {
          swipeRef.current = null;
          if (e.target instanceof Element && e.target.closest('.media-surface')) return;
          if (e.touches.length === 2 && current.type === 'image') {
            const dx = e.touches[0]!.clientX - e.touches[1]!.clientX;
            const dy = e.touches[0]!.clientY - e.touches[1]!.clientY;
            dragRef.current = lastTapRef.current = null;
            pinchRef.current = { dist: Math.hypot(dx, dy), zoom };
            swipeRef.current = null;
          } else if (e.touches.length === 1 && zoom <= 1) {
            swipeRef.current = { x: e.touches[0]!.clientX, y: e.touches[0]!.clientY };
          }
        }}
        onTouchMove={(e) => {
          if (e.touches.length === 2 && pinchRef.current) {
            const dx = e.touches[0]!.clientX - e.touches[1]!.clientX;
            const dy = e.touches[0]!.clientY - e.touches[1]!.clientY;
            const ratio = Math.hypot(dx, dy) / Math.max(1, pinchRef.current.dist);
            changeZoom(pinchRef.current.zoom * ratio);
          }
        }}
        onTouchEnd={(e) => {
          pinchRef.current = null;
          if (swipeRef.current && zoom <= 1 && e.changedTouches[0]) {
            const dx = e.changedTouches[0].clientX - swipeRef.current.x;
            const dy = e.changedTouches[0].clientY - swipeRef.current.y;
            if (Math.abs(dx) > 64 && Math.abs(dx) > Math.abs(dy) * 1.8) {
              stepAcross(dx < 0 ? 1 : -1);
            }
          }
          swipeRef.current = null;
        }}
        onClick={(e) => {
          if (e.target === e.currentTarget && zoom <= 1) onClose();
        }}
      >
        <div
          style={
            current.type === 'image'
              ? {
                  transform: `translate(${pan.x}px, ${pan.y}px) scale(${zoom})`,
                  transition: dragRef.current || pinchRef.current ? 'none' : undefined,
                }
              : undefined
          }
        >
          {'render' in current ? current.render() : 'url' in current ? (
            <img key={current.id} src={current.url} alt={current.caption ?? title ?? t('图片预览')} />
          ) : current.type === 'image' ? (
            <CoverImage
              key={current.id}
              authorization={current.authorization}
              alt={current.caption ?? title ?? t('图片预览')}
              eager
            />
          ) : (
            <LightboxVideo key={current.id} authorization={current.authorization} format={current.format} />
          )}
        </div>
      </div>

      <footer className="media-lightbox-footer">
        {items.length > 1 && (
          <button type="button" className="chip" aria-label={t('上一张')} title={t('上一张')}
            aria-disabled={index <= 0} onClick={() => step(-1)}>
            <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              <path d="m15 5-7 7 7 7" />
            </svg>
            <span>{t('上一张')}</span>
          </button>
        )}
        {current.caption && <span className="muted" dir="auto">{current.caption}</span>}
        {items.length > 1 && (
          <button type="button" className="chip" aria-label={t('下一张')} title={t('下一张')}
            aria-disabled={index >= items.length - 1} onClick={() => step(1)}>
            <span>{t('下一张')}</span>
            <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              <path d="m9 5 7 7-7 7" />
            </svg>
          </button>
        )}
      </footer>
    </dialog></PlaybackSession>
  );
}
