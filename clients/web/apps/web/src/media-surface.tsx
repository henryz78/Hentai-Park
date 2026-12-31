import { usePreferences } from './preferences.js';
import { playbackTime as time, timelineStyle, useSeekPreview } from './seek-preview.js';
import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { t } from './i18n.js';
import './media-surface.css';

export { timelineStyle } from './seek-preview.js';

export function PlayIcon({ playing }: { playing: boolean }) {
  return (
    <svg width="24" height="24" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
      <path d={playing ? 'M6 4h4v16H6zm8 0h4v16h-4z' : 'M7 3v18l15-9z'} />
    </svg>
  );
}

export function VolumeIcon({ silent }: { silent: boolean }) {
  return (
    <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="1.8" aria-hidden="true">
      <path d="M3 9h4l5-5v16l-5-5H3z" />
      <path d={silent ? 'M16 9l6 6m0-6l-6 6' : 'M15 8q4 4 0 8m3-11q7 7 0 14'} />
    </svg>
  );
}

function VideoSubtitles({ media }: { media: HTMLVideoElement }) {
  const [options, setOptions] = useState<TextTrack[]>([]);
  const [selected, setSelected] = useState(-1);
  useEffect(() => {
    const list = media.textTracks;
    const update = () => {
      const tracks = Array.from(list).filter((track) => track.kind === 'captions' || track.kind === 'subtitles');
      setOptions(tracks);
      setSelected(tracks.findIndex((track) => track.mode === 'showing'));
    };
    update();
    list.addEventListener('addtrack', update);
    list.addEventListener('removetrack', update);
    list.addEventListener('change', update);
    media.addEventListener('loadedmetadata', update);
    return () => {
      list.removeEventListener('addtrack', update);
      list.removeEventListener('removetrack', update);
      list.removeEventListener('change', update);
      media.removeEventListener('loadedmetadata', update);
    };
  }, [media]);

  if (!options.length) return null;
  return (
    <label className="media-subtitles">
      {t('字幕')}
      <select
        value={selected}
        onChange={(event) => {
          const next = Number(event.target.value);
          options.forEach((track, index) => {
            track.mode = index === next ? 'showing' : 'disabled';
          });
          setSelected(next);
        }}
      >
        <option value="-1">{t('关')}</option>
        {options.map((track, index) => (
          <option key={index} value={index} dir="auto">
            {track.label || track.language || String(index + 1)}
          </option>
        ))}
      </select>
    </label>
  );
}

/** Owns only presentation and input. The caller retains loading, authorization and progress. */
export function MediaSurface({
  children,
  settings,
  live = false,
  active = true,
  audio = false,
  audioHeading = false,
  title,
  artwork,
  subtitle,
  directory,
  adjacent,
  subtitleFailure,
}: {
  children: ReactNode;
  settings?: ReactNode;
  live?: boolean;
  active?: boolean;
  audio?: boolean;
  audioHeading?: boolean;
  title?: string;
  artwork?: ReactNode;
  subtitle?: string;
  directory?: ReactNode;
  adjacent?: { previous?: string; next?: string };
  subtitleFailure?: { message: string; retry: () => void } | undefined;
}) {
  const prefs = usePreferences();
  const seconds = Number(prefs.settings.videoDoubleTapSeekSeconds ?? 5);
  const holdRate = Number(prefs.settings.videoLongPressSpeed ?? 2);
  const root = useRef<HTMLDivElement>(null),
    menuButton = useRef<HTMLButtonElement>(null);
  const [media, setMedia] = useState<HTMLMediaElement | null>(null),
    [playing, setPlaying] = useState(false),
    [position, setPosition] = useState(0),
    [duration, setDuration] = useState(0),
    [hasMetadata, setHasMetadata] = useState(false),
    [volume, setVolume] = useState(1),
    [open, setOpen] = useState(false),
    [error, setError] = useState(''),
    [ratio, setRatio] = useState<number>(),
    [boost, setBoost] = useState(false);
  const [awake, setAwake] = useState(true),
    [focused, setFocused] = useState(false),
    [native, setNative] = useState(false),
    [target, setTarget] = useState<number | null>(null);
  const idle = useRef<ReturnType<typeof setTimeout> | undefined>(undefined),
    targetRef = useRef<number | null>(null);
  const [preview, setPreview] = useState<number | null>(null);
  const panelId = useId();
  const [full, setFull] = useState(false);
  const [brightness, setBrightness] = useState(1);
  const [transform, setTransform] = useState({ x: 0, y: 0, scale: 1, angle: 0 });
  const pinch = useRef<{ x: number; y: number; distance: number; angle: number; start: typeof transform } | null>(null);
  const resetPicture = () => {
    pinch.current = null;
    setBrightness(1);
    setTransform({ x: 0, y: 0, scale: 1, angle: 0 });
  };
  const adjusted =
    brightness !== 1 || transform.x !== 0 || transform.y !== 0 || transform.scale !== 1 || transform.angle !== 0;
  const measure = (touches: React.TouchList) => {
    const a = touches[0]!,
      b = touches[1]!;
    return {
      x: (a.clientX + b.clientX) / 2,
      y: (a.clientY + b.clientY) / 2,
      distance: Math.max(1, Math.hypot(b.clientX - a.clientX, b.clientY - a.clientY)),
      angle: (Math.atan2(b.clientY - a.clientY, b.clientX - a.clientX) * 180) / Math.PI,
    };
  };
  const [feedback, setFeedback] = useState('');
  const notice = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const flash = (text: string) => {
    clearTimeout(notice.current);
    setFeedback(text);
    notice.current = setTimeout(() => setFeedback(''), 850);
  };
  const reveal = () => {
    setAwake(true);
    clearTimeout(idle.current);
    idle.current = setTimeout(() => setAwake(false), 2800);
  };
  useEffect(() => {
    reveal();
    return () => clearTimeout(idle.current);
  }, [playing, open]);
  const tap = useRef<{ at: number; x: number; y: number; timer: number } | null>(null);
  const pointer = useRef<{
    id: number;
    x: number;
    y: number;
    time: number;
    rate?: number;
    seek?: number;
    resume?: boolean;
    hold?: number;
    vertical?: 'light' | 'volume';
    initial?: number;
    muted?: boolean;
  } | null>(null);
  const cancelTap = () => {
    clearTimeout(tap.current?.timer);
    tap.current = null;
  };
  const play = (element: HTMLMediaElement) => {
    setError('');
    void element.play().catch((reason: unknown) => {
      // Pausing a pending play request or replacing a source cancels its promise.
      if (reason instanceof DOMException && reason.name === 'AbortError') return;
      if (element.paused && root.current?.contains(element)) setError(t('播放未能开始，请重试。'));
    });
  };
  const finish = (commit = false, resume = true) => {
    const drag = pointer.current;
    pointer.current = null;
    if (!drag || !media) return;
    clearTimeout(drag.hold);
    if (drag.rate !== undefined) {
      media.playbackRate = drag.rate;
      setBoost(false);
    }
    if (drag.vertical && !commit && drag.initial !== undefined) {
      if (drag.vertical === 'light') setBrightness(drag.initial);
      else {
        media.volume = drag.initial;
        media.muted = drag.muted ?? false;
      }
    }
    if (drag.seek !== undefined) {
      setPreview(null);
      if (commit) seek(drag.seek);
      if (resume && drag.resume && !document.hidden && !root.current?.closest('[inert],[hidden]')) play(media);
    }
  };
  useEffect(() => {
    if (!open) return;
    const panel = root.current?.querySelector<HTMLElement>('.media-settings');
    panel?.querySelector<HTMLButtonElement>('header button')?.focus({ preventScroll: true });
    if (panel) {
      panel.scrollTop = 0;
      panel.scrollIntoView({ block: 'nearest' });
    }
    const outside = (event: globalThis.PointerEvent) => {
      if (event.target instanceof Node && !root.current?.contains(event.target)) setOpen(false);
    };
    document.addEventListener('pointerdown', outside);
    return () => document.removeEventListener('pointerdown', outside);
  }, [open]);
  useEffect(() => {
    const picture = root.current?.querySelector('.media-picture');
    if (!picture) return;
    let current: HTMLMediaElement | null = null;
    const attach = () => {
      const next = picture.querySelector('video,audio') as HTMLMediaElement | null;
      if (next !== current) {
        current = next;
        setMedia(next);
        setTarget(null);
        setError('');
        if (!next) setOpen(false);
        setFeedback('');
      }
    };
    const observer = new MutationObserver(attach);
    observer.observe(picture, { childList: true, subtree: true });
    attach();
    return () => observer.disconnect();
  }, []);
  useEffect(() => {
    const element = media;
    if (!element) return;
    element.controls = native;
    const update = () => {
      setPlaying(!element.paused && !element.ended);
      setPosition((targetRef.current ?? element.currentTime) || 0);
      setHasMetadata(element.readyState >= HTMLMediaElement.HAVE_METADATA);
      setDuration(Number.isFinite(element.duration) && element.duration > 0 ? element.duration : 0);
      setVolume(element.muted ? 0 : element.volume);
      if (element instanceof HTMLVideoElement)
        setRatio(element.videoHeight ? element.videoWidth / element.videoHeight : undefined);
    };
    const settled = () => {
      targetRef.current = null;
      setTarget(null);
      update();
    };
    const failed = () => {
      targetRef.current = null;
      setTarget(null);
      update();
    };
    const events = [
      'timeupdate',
      'durationchange',
      'loadedmetadata',
      'play',
      'pause',
      'ended',
      'volumechange',
      'emptied',
    ];
    events.forEach((name) => element.addEventListener(name, update));
    element.addEventListener('seeked', settled);
    element.addEventListener('error', failed);
    update();
    return () => {
      events.forEach((name) => element.removeEventListener(name, update));
      element.removeEventListener('seeked', settled);
      element.removeEventListener('error', failed);
      targetRef.current = null;
      element.controls = true;
    };
  }, [media, native]);
  useEffect(() => {
    const cancel = () => {
      cancelTap();
      finish(false, false);
      pinch.current = null;
    };
    window.addEventListener('blur', cancel);
    window.addEventListener('hp:app-locked', cancel);
    document.addEventListener('visibilitychange', cancel);
    return () => {
      cancel();
      clearTimeout(notice.current);
      window.removeEventListener('blur', cancel);
      window.removeEventListener('hp:app-locked', cancel);
      document.removeEventListener('visibilitychange', cancel);
    };
  }, [media, native]);
  const toggle = () => {
    if (!media) return;
    if (media.paused) play(media);
    else media.pause();
  };
  const seek = (value: number) => {
    if (live || !media || !Number.isFinite(value) || !duration) return;
    const next = Math.max(0, Math.min(duration, value));
    targetRef.current = next;
    setTarget(next);
    setPosition(next);
    media.currentTime = next;
  };
  const { preview: seekPreview, handlers: seekHandlers } = useSeekPreview(media, seek);
  const close = () => {
    setOpen(false);
    menuButton.current?.focus();
  };
  const video =
    media instanceof HTMLVideoElement ? (media as HTMLVideoElement & { webkitEnterFullscreen?: () => void }) : null;
  useEffect(() => {
    const update = () => {
      const fullRoot = document.fullscreenElement ?? root.current?.closest('[data-viewport-playback]');
      const inFullscreen = active && !!fullRoot && !!root.current && fullRoot.contains(root.current);
      setFull(inFullscreen);
      if (!inFullscreen) {
        cancelTap();
        finish();
        resetPicture();
      }
    };
    update();
    const escape = (event: KeyboardEvent) => {
      const host = root.current?.closest('[data-viewport-playback]');
      if (event.key !== 'Escape' || !active || !host || event.defaultPrevented) return;
      host.removeAttribute('data-viewport-playback');
      update();
    };
    document.addEventListener('fullscreenchange', update);
    document.addEventListener('keydown', escape);
    return () => {
      document.removeEventListener('fullscreenchange', update);
      document.removeEventListener('keydown', escape);
    };
  }, [media, active]);
  const toggleFullscreen = async () => {
    setError('');
    try {
      const host = root.current?.closest('[data-vertical-playback]')?.closest('.short-video-page, .watch-host');
      if (document.fullscreenElement) return await document.exitFullscreen();
      if (host?.hasAttribute('data-viewport-playback')) {
        host.removeAttribute('data-viewport-playback');
        setFull(false);
        resetPicture();
        return;
      }
      if (document.fullscreenEnabled && root.current) {
        try {
          return await (host ?? root.current).requestFullscreen();
        } catch (reason) {
          if (!host && !video?.webkitEnterFullscreen) throw reason;
        }
      }
      // iPhone's video-only fullscreen moves input outside the document.
      if (host) {
        host.setAttribute('data-viewport-playback', '');
        setFull(true);
      } else video?.webkitEnterFullscreen?.();
    } catch {
      setError(t('全屏不可用'));
    }
  };
  const toggleMute = () => {
    if (!media) return;
    if (!media.volume) {
      media.volume = 0.5;
      media.muted = false;
    } else media.muted = !media.muted;
  };
  // Progressive media may be playing before the browser knows its total length.
  const displayedTime = duration ? Math.min(seekPreview ?? preview ?? target ?? position, duration) : position;
  const trackLink = (next: boolean) => {
    if (!adjacent?.previous && !adjacent?.next) return null;
    const href = next ? adjacent.next : adjacent.previous;
    const label = t(next ? '下一条' : '上一条');
    const icon = <svg width="26" height="26" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
      <path d={next ? 'M5 5.5v13L15 12zM16.5 5h2.5v14h-2.5z' : 'M19 5.5v13L9 12zM5 5h2.5v14H5z'} />
    </svg>;
    const props = { className: next ? 'audio-next' : 'audio-previous', 'aria-label': label, title: label };
    return href ? <a {...props} href={href}>{icon}</a> : <button {...props} type="button" disabled>{icon}</button>;
  };
  const volumeControl = media ? (
    <label className="media-volume">
      <span>{t('音量')}</span>
      <input
        type="range"
        aria-label={t('音量')}
        min={0}
        max={1}
        step={0.05}
        value={volume}
        style={timelineStyle(volume, 1)}
        aria-valuetext={Math.round(volume * 100) + '%'}
        onChange={(event) => {
          media.muted = false;
          media.volume = Number(event.target.value);
        }}
      />
    </label>
  ) : null;
  const soundControls = (
    <>
      <button type="button" className="media-mute"
        aria-label={t(volume ? '静音' : '取消静音')}
        title={t(volume ? '静音' : '取消静音')} onClick={toggleMute}>
        <VolumeIcon silent={!volume} />
      </button>
      {volumeControl}
    </>
  );
  return (
    <div
      ref={root}
      className={'media-surface' + (audio ? ' media-surface-audio' : '')}
      data-native={native}
      data-live={live}
      data-scrubbing={preview !== null || seekPreview !== null}
      data-controls-visible={audio || awake || !playing || open || focused || preview !== null || seekPreview !== null}
      data-portrait={ratio !== undefined && ratio < 1}
      onPointerDownCapture={(event) => {
        if (event.target !== video) cancelTap();
      }}
      onPointerMove={(event) => {
        if (event.pointerType === 'mouse' && !pointer.current) reveal();
      }}
      onFocusCapture={(event) => {
        setFocused(event.target !== event.currentTarget && event.target.matches(':focus-visible'));
        reveal();
      }}
      onBlurCapture={(event) => {
        if (!event.currentTarget.contains(event.relatedTarget as Node)) {
          setFocused(false);
          if (event.relatedTarget) setOpen(false);
        }
      }}
      style={ratio ? ({ '--media-ratio': ratio } as React.CSSProperties) : undefined}
      tabIndex={0}
      role="group"
      aria-label={t(audio ? '音声播放器' : '视频播放器')}
      onKeyDown={(event) => {
        reveal();
        if (event.key === 'Escape' && open && !root.current?.querySelector('dialog[open]')) {
          event.preventDefault();
          close();
          return;
        }
        if (
          event.defaultPrevented ||
          event.nativeEvent.isComposing ||
          event.target !== event.currentTarget ||
          open ||
          native ||
          !media ||
          event.altKey ||
          event.ctrlKey ||
          event.metaKey ||
          event.shiftKey ||
          pointer.current
        )
          return;
        const key = event.key.toLowerCase();
        if (![' ', 'k', 'arrowleft', 'arrowright', 'arrowup', 'arrowdown', 'm', 'f'].includes(key)) return;
        if ((key === 'arrowup' || key === 'arrowdown') && root.current?.closest('[data-vertical-playback]')) return;
        if (key === 'f' && (audio || (!document.fullscreenEnabled && !video?.webkitEnterFullscreen &&
          !root.current?.closest('[data-vertical-playback]')))) return;
        event.preventDefault();
        cancelTap();
        if (event.repeat && !key.startsWith('arrow')) return;
        if (key === ' ' || key === 'k') toggle();
        else if (key === 'f') void toggleFullscreen();
        else if (key === 'm') toggleMute();
        else if (key === 'arrowleft' || key === 'arrowright') {
          if (!live && duration) {
            const delta = key === 'arrowleft' ? -10 : 10;
            seek(media.currentTime + delta);
            flash((delta > 0 ? '+' : '−') + '10');
          }
        } else {
          media.muted = false;
          media.volume = Math.max(0, Math.min(1, media.volume + (key === 'arrowup' ? 0.05 : -0.05)));
          flash(Math.round(media.volume * 100) + '%');
        }
      }}
    >
      <div
        className="media-picture"
        style={
          full && !native
            ? {
                transform:
                  'translate(' +
                  transform.x +
                  'px,' +
                  transform.y +
                  'px) rotate(' +
                  transform.angle +
                  'deg) scale(' +
                  transform.scale +
                  ')',
                filter: brightness === 1 ? undefined : 'brightness(' + brightness + ')',
              }
            : undefined
        }
        onTouchStart={(event) => {
          if (!full || native || open || event.touches.length !== 2) return;
          cancelTap();
          finish();
          pinch.current = { ...measure(event.touches), start: transform };
        }}
        onTouchMove={(event) => {
          const original = pinch.current;
          if (!original || event.touches.length !== 2) return;
          const next = measure(event.touches),
            start = original.start;
          const scale = Math.min(4, Math.max(0.4, (start.scale * next.distance) / original.distance));
          const dx = event.currentTarget.clientWidth * 0.45,
            dy = event.currentTarget.clientHeight * 0.45;
          setTransform({
            scale,
            angle: start.angle + next.angle - original.angle,
            x: Math.min(dx, Math.max(-dx, start.x + next.x - original.x)),
            y: Math.min(dy, Math.max(-dy, start.y + next.y - original.y)),
          });
        }}
        onTouchEnd={() => {
          if (!pinch.current) return;
          pinch.current = null;
          setTransform((value) => ({ ...value, angle: (Math.round(value.angle / 90) * 90) % 360 }));
          reveal();
        }}
        onTouchCancel={() => {
          if (pinch.current) setTransform(pinch.current.start);
          pinch.current = null;
        }}
        onPointerDown={(event) => {
          if (native || audio || event.button !== 0 || !video || event.target !== video) return;
          if (open) {
            close();
            return;
          }
          if (full && event.pointerType === 'touch' && event.clientY < 56) return;
          if (!event.isPrimary || pointer.current) {
            cancelTap();
            finish();
            return;
          }
          root.current?.focus({ preventScroll: true });
          video.setPointerCapture(event.pointerId);
          if (event.pointerType === 'mouse') reveal();
          pointer.current = { id: event.pointerId, x: event.clientX, y: event.clientY, time: video.currentTime };
          if (!live && !video.paused)
            pointer.current.hold = window.setTimeout(() => {
              const drag = pointer.current;
              if (!drag || drag.seek !== undefined || video.paused) return;
              cancelTap();
              drag.rate = video.playbackRate;
              video.playbackRate = holdRate;
              setBoost(true);
            }, 450);
        }}
        onPointerMove={(event) => {
          const drag = pointer.current;
          if (!video || drag?.id !== event.pointerId || drag.rate !== undefined) return;
          const dx = event.clientX - drag.x,
            dy = event.clientY - drag.y;
          if (
            full && !root.current?.closest('[data-vertical-playback]') &&
            drag.seek === undefined &&
            !drag.vertical &&
            Math.abs(dy) > 12 &&
            Math.abs(dy) > Math.abs(dx) * 1.4
          ) {
            cancelTap();
            clearTimeout(drag.hold);
            drag.vertical = drag.x < innerWidth / 2 ? 'light' : 'volume';
            drag.initial = drag.vertical === 'light' ? brightness : video.volume;
            drag.muted = video.muted;
          }
          if (drag.vertical) {
            const value = Math.min(
              1,
              Math.max(drag.vertical === 'light' ? 0.15 : 0, drag.initial! - dy / Math.max(1, innerHeight * 0.7)),
            );
            if (drag.vertical === 'light') setBrightness(value);
            else {
              video.muted = false;
              video.volume = value;
            }
            flash(Math.round((drag.vertical === 'light' ? value : video.volume) * 100) + '%');
            return;
          }
          if (drag.seek === undefined) {
            if (Math.hypot(dx, dy) < 12) return;
            cancelTap();
            if (live || !duration || Math.abs(dx) < Math.abs(dy) * 1.4) {
              finish();
              return;
            }
            clearTimeout(drag.hold);
            drag.resume = !video.paused;
            video.pause();
          }
          // Preview only. A cancelled drag must not move the saved playback position.
          drag.seek = Math.max(
            0,
            Math.min(duration, drag.time + (dx / Math.max(1, video.clientWidth)) * Math.min(120, duration)),
          );
          setPreview(drag.seek);
        }}
        onPointerUp={(event) => {
          const drag = pointer.current;
          if (!video || drag?.id !== event.pointerId) return;
          finish(true);
          if (drag.vertical || drag.rate !== undefined || drag.seek !== undefined) return;
          const { clientX: x, clientY: y } = event,
            now = performance.now();
          const mouse = event.pointerType === 'mouse';
          const twice =
            tap.current && now - tap.current.at < 310 && Math.hypot(tap.current.x - x, tap.current.y - y) < 44;
          cancelTap();
          if (!twice) {
            tap.current = {
              at: now,
              x,
              y,
              timer: window.setTimeout(() => {
                tap.current = null;
                if (mouse) {
                  if (!document.hidden && video.isConnected && !video.closest('[hidden],[inert]')) toggle();
                } else if (awake && playing) {
                  setAwake(false);
                  setFocused(false);
                } else reveal();
              }, mouse ? 240 : 310),
            };
            return;
          }
          if (mouse) {
            void toggleFullscreen();
            return;
          }
          const rect = root.current!.getBoundingClientRect();
          const fraction = (x - rect.left) / rect.width;
          const delta = fraction < 0.2 ? -seconds : fraction > 0.8 ? seconds : 0;
          if (!delta) toggle();
          else if (!live && duration) {
            seek(video.currentTime + delta);
            flash((delta > 0 ? '+' : '−') + seconds);
          }
          reveal();
        }}
        onPointerCancel={() => {
          cancelTap();
          finish();
        }}
        onLostPointerCapture={(event) => {
          if (pointer.current?.id === event.pointerId) finish();
        }}
      >
        {children}
      </div>
      {audio ? (
        <div className="audio-now-playing">
          <div className="audio-artwork">
            {artwork || (
              <svg viewBox="0 0 100 100" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
                <circle cx="50" cy="50" r="32" />
                <circle cx="50" cy="50" r="9" />
                <path d="M50 18a32 32 0 0 1 32 32M50 29a21 21 0 0 1 21 21" />
              </svg>
            )}
          </div>
          <div>
            {audioHeading ? (
              <h1 dir="auto" title={subtitle || title}>{subtitle || title || t('音声')}</h1>
            ) : <strong dir="auto" title={subtitle || title}>{subtitle || title || t('音声')}</strong>}
            {title && subtitle && subtitle.trim() !== title.trim() ? <span dir="auto" title={title}>{title}</span> : null}
          </div>
        </div>
      ) : null}
      {media && !native && !audio && !open && (
        <>
          {full && adjusted && (
            <button type="button" className="media-reset" onClick={resetPicture}>
              {t('重置')}
            </button>
          )}
          {full && title && (
            <div className="media-topline" dir="auto">
              {title}
            </div>
          )}
          {!playing && preview === null && seekPreview === null && (
            <button type="button" className="media-center" tabIndex={-1} aria-label={t('播放')} onClick={toggle}>
              <svg viewBox="0 0 24 24" width="30" height="30" fill="currentColor" aria-hidden="true">
                <path d="M7 3v18l15-9z" />
              </svg>
            </button>
          )}
        </>
      )}
      {boost || feedback || preview !== null ? (
        <span className="media-boost" role="status">
          {boost ? holdRate + '×' : preview !== null ? time(preview) + ' / ' + time(duration) : feedback}
        </span>
      ) : null}
      {media && !native ? (
        <div className="media-control-layer">
          {live ? (
            <div className="media-live-row">
              <span className="media-live-dot" />
              {t('直播')}
            </div>
          ) : (
            <div className="media-progress">
              <input
                type="range"
                aria-label={t('播放位置')}
                min={0}
                max={duration || 1}
                step={0.1}
                value={duration ? displayedTime : 0}
                aria-valuetext={duration ? time(displayedTime) + ' / ' + time(duration) : undefined}
                style={timelineStyle(displayedTime, duration)}
                disabled={!duration}
                {...seekHandlers}
              />
              <span className="media-clock">
                <span>{duration || hasMetadata || playing || displayedTime > 0 ? time(displayedTime) : t('正在加载')}</span>
                {duration > 0 && <span>{audio ? '' : ' / '}{time(duration)}</span>}
              </span>
            </div>
          )}
          <div className="media-actions">
            <div className="media-leading-actions">
              {audio && trackLink(false)}
              <button className="media-play" type="button" onClick={toggle} aria-label={t(playing ? '暂停' : '播放')} title={t(playing ? '暂停' : '播放')}>
                <PlayIcon playing={playing} />
              </button>
              {audio ? (
                <>
                  <button
                    className="media-rewind"
                    disabled={!duration}
                    type="button"
                    aria-label={t('后退15秒')}
                    onClick={() => seek(position - 15)}
                  >
                    <svg
                      width="24"
                      height="24"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="1.7"
                      aria-hidden="true"
                    >
                      <path d="M5.3 6.3A9.5 9.5 0 1 1 2.5 13M5.3 1.8v4.5h4.5" />
                    </svg>
                    <span>15</span>
                  </button>
                  <button
                    className="media-forward"
                    disabled={!duration}
                    type="button"
                    aria-label={t('前进15秒')}
                    onClick={() => seek(position + 15)}
                  >
                    <svg
                      width="24"
                      height="24"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="1.7"
                      aria-hidden="true"
                    >
                      <path d="M18.7 6.3A9.5 9.5 0 1 0 21.5 13M18.7 1.8v4.5h-4.5" />
                    </svg>
                    <span>15</span>
                  </button>
                </>
              ) : null}
              {audio && trackLink(true)}
              {!audio && soundControls}
            </div>
            <div className="media-trailing-actions">
              {directory}
              {audio && soundControls}
              <button
                ref={menuButton}
                type="button"
                aria-label={t('播放设置')}
                title={t('播放设置')}
                aria-expanded={open}
                aria-controls={panelId}
                onClick={() => {
                  cancelTap();
                  finish();
                  setOpen((value) => !value);
                }}
              >
                <svg
                  className="media-compact-icon"
                  width="22"
                  height="22"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="2"
                  aria-hidden="true"
                >
                  <path d="M3 7h4m4 0h10M3 17h10m4 0h4" />
                  <circle cx="9" cy="7" r="2" />
                  <circle cx="15" cy="17" r="2" />
                </svg>
              </button>
              {!audio && (document.fullscreenEnabled || video?.webkitEnterFullscreen || root.current?.closest('[data-vertical-playback]')) ? (
                <button type="button" aria-label={t(full ? '退出全屏' : '全屏')} title={t(full ? '退出全屏' : '全屏')} onClick={toggleFullscreen}>
                  <svg
                    className="media-compact-icon"
                    width="22"
                    height="22"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="2"
                    aria-hidden="true"
                  >
                    <path d={full ? 'M10 4v6H4m10-6v6h6M4 14h6v6m4 0v-6h6' : 'M4 10V4h6m4 0h6v6m0 4v6h-6m-4 0H4v-6'} />
                  </svg>
                </button>
              ) : null}
            </div>
          </div>
        </div>
      ) : null}
      <section id={panelId} hidden={!open} className="media-settings" aria-label={t('播放设置')}>
        <header>
          <div>
            <strong>{t('播放设置')}</strong>
          </div>
          <button type="button" onClick={close}>
            {t('关闭')}
          </button>
        </header>
        {volumeControl}
        {settings ||
          (!live && (
            <label>
              {t('播放速度')}
              <select
                defaultValue={media?.playbackRate ?? 1}
                onChange={(event) => {
                  if (media) media.playbackRate = Number(event.target.value);
                }}
              >
                {[0.5, 1, 1.25, 1.5, 2].map((rate) => (
                  <option key={rate} value={rate}>
                    {rate}×
                  </option>
                ))}
              </select>
            </label>
          ))}
        {video && !live && <>
          <label>{t('双击快进/快退秒数')}
            <select value={seconds} disabled={!prefs.ready} onChange={event=>void prefs.save({videoDoubleTapSeekSeconds:Number(event.target.value)})}>
              {[5,10,15,30].map(value=><option key={value} value={value}>{value}</option>)}
            </select>
          </label>
          <label>{t('长按倍速')}
            <select value={holdRate} disabled={!prefs.ready} onChange={event=>void prefs.save({videoLongPressSpeed:Number(event.target.value)})}>
              {[2,3,4].map(value=><option key={value} value={value}>{value}×</option>)}
            </select>
          </label>
          {prefs.error && <p role="alert">{prefs.error}</p>}
        </>}
        {media instanceof HTMLVideoElement && <VideoSubtitles media={media} />}
        {open && video && subtitleFailure && (
          <div className="media-subtitle-warning">
            <div role="status">
              <strong>{t('部分字幕不可用')}</strong>
              <bdi>{subtitleFailure.message}</bdi>
            </div>
            <button type="button" className="chip" onClick={() => {
              root.current?.querySelector<HTMLSelectElement>('.media-subtitles select')?.focus();
              subtitleFailure.retry();
            }}>
              {t('重新加载字幕')}
            </button>
          </div>
        )}
        <button
          type="button"
          onClick={() => {
            resetPicture();
            setNative(true);
            setOpen(false);
          }}
        >
          {t('使用浏览器播放控件')}
        </button>
      </section>
      {!open && video && subtitleFailure && (
        <div className="media-subtitle-retry" role="status">
          <button type="button" title={subtitleFailure.message} onClick={() => {
            (menuButton.current ?? root.current)?.focus();
            subtitleFailure.retry();
          }}>
            {t('重新加载字幕')}
          </button>
        </div>
      )}
      {(!media || native) && directory}
      {native ? (
        <button className="media-native-return" onClick={() => setNative(false)}>
          {t('恢复播放器控件')}
        </button>
      ) : null}
      {error ? (
        <p className="media-control-error" role="alert">
          {error}
        </p>
      ) : null}
    </div>
  );
}
