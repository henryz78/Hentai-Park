import { OfflineCaptions } from '../offline-captions.js';
import { PlaybackSession, usePlaybackSession, useSessionSound } from '../playback-session.js';
import { CueTimeline, VoiceTimeline, consumeJump } from '../voice-timeline.js';
import { ownMediaControls } from '../media-session.js';
import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { StatusMessage } from '@hentai-park/design-system';
import { chapterIdentityKey } from '@hentai-park/domain-model';
import { ApiError, api, request, type OfflineContent, directImageUrl, mediaUrl, type MediaTokenRequest, type ReaderPayload } from '../api.js';
import { navigateClick } from '../app/app-context.js';
import { MediaChoices, ReaderNavigation, navigationPath, type ChapterNavigation } from '../content-controls.js';
import { LocalImage, OfflineMedia, OfflineDocument, OfflineReader } from '../data-controls.js';
import { CoverImage } from '../cover-image.js';
import { getLanguage, t } from '../i18n.js';
import { ImageReaderLayout } from '../image-reader-layout.js';
import { cropComicMargins, restoreImage } from '../image-transform.js';
import { DiscoveryTitle } from '../discovery-translation.js';
import { SelectedTextTranslation, TranslateText, TranslatedTag } from '../language-tools.js';
import { TimedMessages } from '../timed-messages.js';
import { LiveChat } from '../live-chat.js';
import { loadHls, playerModuleError } from '../load-hls.js';
import { useMediaGrant } from '../media-grant.js';
import { useVerticalPlayback } from '../vertical-playback.js';
import { MediaSurface } from '../media-surface.js';
import { onScrollIntent, useMediaLifecycle, useSharedState, type ProgressState } from '../native.js';
import { NovelReader } from '../novel-reader.js';
import { StateView, errorMessage, useAsync } from '../page-ui.js';
import { usePreferences } from '../preferences.js';
import { ReadingChrome } from '../reading-chrome.js';
import { RecordingControls } from '../recording-controls.js';
import { FavoriteButton } from '../shared/favorite-button.js';
import { MediaDownloadButton } from '../shared/media-download-button.js';
import { MediaLightboxModal, type LightboxMediaItem } from '../shared/media-lightbox.js';
import { ControlledWebPlayer } from '../web-player.js';

export function AuthorizedImage({
  authorization,
  alt,
  transform,
  cropMargins = false,
  width,
  height,
  retryGeneration = 0,
  active = true,
  controlled = false,
  onRendered,
  className = '',
  retryLabel = t('重试此页'),
}: {
  authorization: NonNullable<ReaderPayload['pages']>[number]['mediaAuthorization'];
  alt: string;
  transform?: NonNullable<ReaderPayload['pages']>[number]['transform'];
  cropMargins?: boolean;
  width?: number;
  height?: number;
  retryGeneration?: number;
  active?: boolean;
  controlled?: boolean;
  onRendered?: (aspect?: number) => void;
  className?: string;
  retryLabel?: string;
}) {
  const canvas = useRef<HTMLCanvasElement | null>(null);
  const imageRef = useRef<HTMLImageElement>(null);
  const root = useRef<HTMLDivElement | null>(null);
  const [near, setNear] = useState(false);
  const [attempt, setAttempt] = useState(0);
  const [fallbackToken, setFallbackToken] = useState<string>();
  const report = useRef(onRendered);
  report.current = onRendered;
  const [loaded, setLoaded] = useState<{ src: string; crop: boolean; aspect: number }>();
  const [canvasReady, setCanvasReady] = useState(false);
  const [measured, setMeasured] = useState<{ resourceKey: string; cropMargins: boolean; width: number; height: number }>();
  const [error, setError] = useState<string>();
  const direct = directImageUrl(authorization);
  const needsCanvas = Boolean(transform || cropMargins);
  // Keep the rendered geometry when the image is unloaded, not the decoded pixels.
  const size = measured?.resourceKey === authorization.resourceKey && measured.cropMargins === cropMargins
    ? measured
    : width && height && width > 0 && height > 0 ? { width, height } : undefined;

  useEffect(() => {
    const node = root.current;
    if (controlled || !node || !active) {
      setNear(false);
      return;
    }
    let visible = false;
    const update = () => setNear(visible && !document.hidden);
    const check = () => {
      const box = node.getBoundingClientRect();
      visible = node.getClientRects().length > 0 && box.bottom > -400 && box.top < window.innerHeight + 400;
      update();
    };
    let observer: IntersectionObserver | undefined;
    if (typeof IntersectionObserver !== 'undefined') {
      observer = new IntersectionObserver(
        (entries) => {
          visible = entries.some((entry) => entry.isIntersecting);
          update();
        },
        { rootMargin: '400px 0px' },
      );
      observer.observe(node);
    } else {
      check();
      window.addEventListener('scroll', check, { passive: true });
      window.addEventListener('resize', check);
    }
    document.addEventListener('visibilitychange', update);
    return () => {
      observer?.disconnect();
      window.removeEventListener('scroll', check);
      window.removeEventListener('resize', check);
      document.removeEventListener('visibilitychange', update);
    };
  }, [active, controlled]);

  useEffect(() => {
    setError(undefined);
    if ((!near && !controlled) || !active || !authorization || direct) return;
    setFallbackToken(undefined);
    const abort = new AbortController();
    let live = true;
    void api
      .mediaToken(authorization, abort.signal)
      .then((value) => {
        if (live) setFallbackToken(value.token);
      })
      .catch((reason) => {
        if (live && !abort.signal.aborted) setError(errorMessage(reason));
      });
    return () => {
      live = false;
      abort.abort();
    };
  }, [authorization, direct, retryGeneration, attempt, near, controlled, active]);

  const shouldRender = (near || controlled) && active;
  let resolvedSrc: string | undefined;
  if (shouldRender) {
    if (direct) {
      if (attempt > 0 || retryGeneration > 0) {
        const url = new URL(direct, window.location.href);
        url.searchParams.set('retry', `${retryGeneration}_${attempt}`);
        resolvedSrc = url.href;
      } else {
        resolvedSrc = direct;
      }
    } else if (fallbackToken) {
      resolvedSrc = mediaUrl(fallbackToken);
    }
  }

  const renderImage = useCallback((image: HTMLImageElement) => {
    try {
      let useCanvas = false;
      if (transform && canvas.current) {
        restoreImage(canvas.current, image, transform);
        if (cropMargins) {
          const tmp = document.createElement('canvas');
          if (cropComicMargins(tmp, canvas.current)) {
            canvas.current.width = tmp.width;
            canvas.current.height = tmp.height;
            canvas.current.getContext('2d')?.drawImage(tmp, 0, 0);
          }
        }
        useCanvas = true;
      } else if (cropMargins && canvas.current) {
        useCanvas = cropComicMargins(canvas.current, image);
      }
      setCanvasReady(useCanvas);
      const rendered = useCanvas ? canvas.current : null;
      const width = rendered?.width ?? image.naturalWidth;
      const height = rendered?.height ?? image.naturalHeight;
      if (width && height && resolvedSrc) {
        setMeasured({ resourceKey: authorization.resourceKey, cropMargins, width, height });
        setLoaded({ src: resolvedSrc, crop: cropMargins, aspect: width / height });
      }
    } catch (reason) { setError(errorMessage(reason)); }
  }, [transform, cropMargins, authorization.resourceKey, resolvedSrc]);
  useEffect(() => {
    const image = imageRef.current;
    if (resolvedSrc && image?.complete && image.naturalWidth && image.currentSrc === image.src) renderImage(image);
    else { setCanvasReady(false); setLoaded(undefined); }
  }, [resolvedSrc, renderImage]);

  const ready = loaded && loaded.src === resolvedSrc && loaded.crop === cropMargins && !error ? loaded.aspect : undefined;
  useEffect(() => {
    if (!ready) return;
    report.current?.(ready);
    return () => report.current?.();
  }, [ready, resolvedSrc]);
  useEffect(() => {
    if (!controlled || !shouldRender || error || ready) return;
    const timer = window.setTimeout(() => setError(t('请求超时，请重试。')), 45000);
    return () => window.clearTimeout(timer);
  }, [controlled, shouldRender, ready, error, attempt, retryGeneration, authorization.resourceKey]);

  return (
    <div
      ref={root}
      className={'authorized-image ' + className}
      style={size ? { aspectRatio: size.width + ' / ' + size.height, '--image-width': size.width + 'px' } as React.CSSProperties : undefined}
    >
      {controlled && shouldRender && !error && !ready && resolvedSrc ?
        <div className="reader-image-loading" role="status">{t('正在加载')}</div> : null}
      {error ? (
        <div className="image-error" role="status">
          <span>{error}</span>
          <button
            className="chip"
            onClick={() => {
              setAttempt((value) => value + 1);
            }}
          >
            {retryLabel}
          </button>
        </div>
      ) : resolvedSrc ? (
        <>
          {needsCanvas ? <canvas ref={canvas} role="img" aria-label={alt} hidden={!canvasReady} /> : null}
          <img
            ref={imageRef}
            src={resolvedSrc}
            crossOrigin={needsCanvas ? 'use-credentials' : undefined}
            alt={needsCanvas && canvasReady ? '' : alt}
            hidden={Boolean(transform || (cropMargins && canvasReady))}
            aria-hidden={needsCanvas && canvasReady ? true : undefined}
            loading={needsCanvas || controlled ? 'eager' : 'lazy'}
            decoding="async"
            onError={() => setError(t('图片加载失败，请重试。'))}
            onLoad={event => renderImage(event.currentTarget)}
          />
        </>
      ) : (
        <div className={size ? 'image-placeholder sized' : 'image-placeholder'} aria-hidden="true">
          {controlled && shouldRender ? t('正在加载') : t('图片待加载')}
        </div>
      )}
    </div>
  );
}

function AuthorizedTrack({
  track,
  selected,
  generation,
  onFailure,
}: {
  track: NonNullable<ReaderPayload['subtitles']>[number];
  selected: boolean;
  generation: number;
  onFailure: (message: string) => void;
}) {
  const [token, setToken] = useState<string>();
  const element = useRef<HTMLTrackElement | null>(null);
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    setToken(undefined);
    if (!selected) return;
    const abort = new AbortController();
    void api
      .mediaToken(track.mediaAuthorization, abort.signal)
      .then((value) => {
        if (abort.signal.aborted) return;
        // Selecting an unloaded track via native controls can put it in ERROR.
        // Firefox won't load a new src on that element. Keep healthy tracks stable.
        if (element.current && element.current.readyState !== HTMLTrackElement.NONE) {
          setRevision((value) => value + 1);
        }
        setToken(value.token);
      })
      .catch((error) => {
        if (!abort.signal.aborted) onFailure(track.label + ' · ' + errorMessage(error));
      });
    return () => abort.abort();
  }, [track.mediaAuthorization, track.label, generation, selected, onFailure]);
  const attach = useCallback((entry: HTMLTrackElement | null) => {
    element.current = entry;
    if (entry && selected && token) {
      entry.track.mode = entry.parentElement instanceof HTMLAudioElement ? 'hidden' : 'showing';
    }
  }, [selected, token]);
  return (
    <track
      ref={attach}
      key={revision}
      src={selected && token ? mediaUrl(token) : undefined}
      label={track.label}
      srcLang={track.language}
      kind="subtitles"
      onErrorCapture={(event) => {
        // Track load failures do not bubble. They must not fail the media itself.
        event.stopPropagation();
        if (selected && token && event.currentTarget.readyState === HTMLTrackElement.ERROR) {
          onFailure(track.label + ' · ' + t('字幕加载失败，可重新加载字幕。'));
        }
      }}
    />
  );
}

export function InlineMedia({
  load,
  reload,
  autoplay = false,
}: {
  autoplay?: boolean;
  load: (signal: AbortSignal) => Promise<ReaderPayload>;
  reload?: (signal: AbortSignal) => Promise<ReaderPayload>;
}) {
  const [attempt, setAttempt] = useState(0);
  const state = useAsync((signal) => (attempt > 0 && reload ? reload(signal) : load(signal)), [load, reload, attempt]);
  const [token, setToken] = useState<string>();
  const [error, setError] = useState<string>();
  const [media, setMedia] = useState<HTMLMediaElement | null>(null);
  useSessionSound(media, true);
  const position = useRef(0);
  const paused = useRef(true);
  const changing = useCallback(() => {
    if (media) {
      position.current = media.currentTime;
      paused.current = media.paused;
    }
  }, [media]);
  const grant = useMediaGrant(state.data?.mediaAuthorization, attempt, changing);
  useEffect(() => {
    setToken(grant.token);
    setError(grant.error);
  }, [grant.token, grant.error]);
  useEffect(() => {
    if (!media || !position.current) return;
    const restore = () => {
      media.currentTime = position.current;
      if (!paused.current) void media.play().catch(() => {});
    };
    media.addEventListener('loadedmetadata', restore, { once: true });
    return () => media.removeEventListener('loadedmetadata', restore);
  }, [media, token]);
  useEffect(() => {
    if (!media || !autoplay || (position.current && paused.current)) return;
    const play = () => {
      if (!document.hidden && !media.closest('[inert],[hidden]')) void media.play().catch(() => {});
    };
    media.addEventListener('canplay', play, { once: true });
    if (media.readyState >= 2) play();
    return () => media.removeEventListener('canplay', play);
  }, [media, autoplay]);
  useEffect(
    () => () => {
      if (media) {
        media.pause();
        media.removeAttribute('src');
        media.load();
      }
    },
    [media],
  );
  return (
    <div className="inline-media-frame">
      <StateView loading={state.loading} error={state.error} empty={false}>
        {state.data ? (
          <ReaderContent
            reader={state.data}
            mediaKind={state.data.mediaKind}
            formatHint={state.data.format}
            token={token}
            mediaError={error}
            initialPage={0}
            retryGeneration={attempt}
            setMedia={setMedia}
            setMediaError={setError}
            onPageChange={() => {}}
            onRetry={() => {
              changing();
              setAttempt((v) => v + 1);
            }}
          />
        ) : null}
      </StateView>
    </div>
  );
}

function ArticleVideo({
  source,
  workId,
  id,
  showBlocked,
}: {
  source: string;
  workId: string;
  id: string;
  showBlocked?: boolean;
}) {
  const load = useCallback(
    (signal: AbortSignal) => api.articleMedia(source, workId, id, signal, showBlocked),
    [source, workId, id, showBlocked],
  );
  return <InlineMedia load={load} autoplay />;
}

function ArticleContent({
  reader,
  initialPage,
  onPageChange,
  navigate,
  showBlocked,
  onFailure,
  visible,
}: {
  showBlocked?: boolean;
  onFailure?: () => void;
  visible: boolean;
  reader: ReaderPayload;
  initialPage: number;
  onPageChange: (page: number, finished?: boolean) => void;
  navigate: (to: string) => void;
}) {
  const [lightboxIndex, setLightboxIndex] = useState<number>();
  const elements = useRef<Array<HTMLDivElement | null>>([]);
  const save = useRef(onPageChange);
  save.current = onPageChange;

  useEffect(() => {
    const target = elements.current[initialPage];
    let restoring = initialPage > 0 && !!target;
    let stopListening: (() => void) | undefined;
    let timeout: number | undefined;
    const stop = () => {
      restoring = false;
      stopListening?.();
      window.clearTimeout(timeout);
      resize.disconnect();
    };
    const restore = () => {
      if (restoring) target?.scrollIntoView({ block: 'start' });
    };
    const resize = new ResizeObserver(restore);
    if (restoring) {
      stopListening = onScrollIntent(stop);
      timeout = window.setTimeout(stop, 4000);
      for (const element of elements.current.slice(0, initialPage + 1)) if (element) resize.observe(element);
      restore();
    }
    const observer = new IntersectionObserver(
      (entries) => {
        if (restoring) return;
        for (const entry of entries) {
          if (entry.isIntersecting) save.current(Number((entry.target as HTMLElement).dataset.block));
        }
      },
      { rootMargin: '-15% 0px -65% 0px' },
    );
    for (const element of elements.current) if (element) observer.observe(element);
    return () => {
      observer.disconnect();
      stop();
    };
  }, [reader]);

  useEffect(() => {
    const stop = () => setLightboxIndex(undefined);
    window.addEventListener('pagehide', stop);
    return () => window.removeEventListener('pagehide', stop);
  }, []);

  const blocks = reader.offlineContent?.blocks ?? reader.blocks ?? [];
  const imageBlocks = blocks.flatMap<LightboxMediaItem>(
    (block, idx) =>
      block.type === 'image'
        ? ['url' in block
            ? { id: String(idx), type: 'image', url: block.url }
            : { id: String(idx), type: 'image', authorization: block.mediaAuthorization }]
        : block.type === 'video' ? [{id:String(idx), type:'video', render:() => 'url' in block
            ? <OfflineMedia key={idx} url={block.url} audio={false} active={visible} autoResume onFailure={onFailure} />
            : <ArticleVideo key={block.id} source={reader.source} workId={reader.workId} id={block.id} showBlocked={showBlocked} />}]
          : [],
  );

  return (
    <article className="article-reader" aria-label={t('文章正文')}>
      <h1>{visible && !reader.offlineContent && reader.workTitle ? <DiscoveryTitle source={reader.source} text={reader.workTitle} /> : reader.workTitle}</h1>
      {blocks.map((block, index) => (
        <div
          key={index}
          data-block={index}
          data-block-type={block.type}
          ref={(element) => {
            elements.current[index] = element;
          }}
        >
          {block.type === 'text' ? (
            <p className="article-text">{visible && !reader.offlineContent && block.text ? <DiscoveryTitle source={reader.source} text={block.text} /> : block.text}</p>
          ) : block.type === 'image' ? (
            <button
              className="article-media-open"
              aria-label={t('查看正文图片 ') + (index + 1)}
              onClick={() => {
                const pos = imageBlocks.findIndex((b) => b.id === String(index));
                if (pos >= 0) setLightboxIndex(pos);
              }}
            >
              {'url' in block ? (
                <LocalImage page={{ index, url: block.url }} onFailure={onFailure} />
              ) : <AuthorizedImage authorization={block.mediaAuthorization} alt={t('正文图片 ') + (index + 1)} />}
            </button>
          ) : (
            <section className="article-video" aria-label={t('帖内视频 ') + (index + 1)}>
                <div className="article-video-poster">
                  {'previewAuthorization' in block && block.previewAuthorization ? (
                    <AuthorizedImage authorization={block.previewAuthorization} alt={t('视频预览')} />
                  ) : null}
                  <button
                    className="article-video-play"
                    aria-label={t('播放视频 ') + (index + 1)}
                    onClick={() => {
                      save.current(index);
                      setLightboxIndex(imageBlocks.findIndex(item => item.id === String(index)));
                    }}
                  >
                    <svg viewBox="0 0 48 48" width="56" height="56" aria-hidden="true">
                      <circle cx="24" cy="24" r="22" fill="rgba(0,0,0,.6)" />
                      <path d="m19 13 17 11-17 11Z" fill="white" />
                    </svg>
                    <span>{t('播放视频')}</span>
                  </button>
                </div>
            </section>
          )}
        </div>
      ))}
      <nav className="tag-row" aria-label={t('文章标签')}>
        {reader.tagLinks?.map((tag) => {
          const href = '/source/' + encodeURIComponent(reader.source) + '?link=' + encodeURIComponent(tag.url);
          return (
            <a className="chip" key={tag.url} href={href} onClick={(event) => navigateClick(event, navigate, href)}>
              {visible ? <TranslatedTag source={reader.source} label={tag.name} /> : tag.name}
            </a>
          );
        })}
      </nav>
      <SelectedTextTranslation />
      <MediaLightboxModal
        open={lightboxIndex !== undefined}
        title={reader.workTitle}
        items={imageBlocks}
        index={lightboxIndex ?? 0}
        onIndexChange={setLightboxIndex}
        onClose={() => setLightboxIndex(undefined)}
      />
    </article>
  );
}

export function ReaderContent({
  reader,
  mediaKind,
  formatHint,
  playbackOptions,
  episodes,
  navigate,
  active = true,
  embedded = false,
  token,
  mediaError,
  initialPage,
  retryGeneration,
  setMedia,
  setMediaError,
  onPageChange,
  onRetry,
  chapterFooter,
}: {
  reader: ReaderPayload;
  mediaKind: string;
  formatHint?: string;
  playbackOptions?: ReactNode;
  episodes?: ReactNode;
  active?: boolean;
  navigate?:(to:string)=>void;
  embedded?: boolean;
  token?: string;
  mediaError?: string;
  initialPage: number;
  retryGeneration: number;
  setMedia: (media: HTMLMediaElement | null) => void;
  setMediaError: (message: string) => void;
  onPageChange: (page: number, finished?: boolean) => void;
  onRetry: () => void;
  chapterFooter?: ReactNode;
}) {
  const prefs = usePreferences();
  const pages = reader.pages ?? [];
  const [rate, setRate] = useState(1);
  const mediaRef = useRef<HTMLMediaElement | null>(null);
  const [timed,setTimed] = useState(false);

  useEffect(() => {
    const preferred = reader.category === 'live' ? 1 : Number(prefs.settings.playbackRate);
    setRate(preferred);
    if (mediaRef.current) { mediaRef.current.defaultPlaybackRate = preferred; mediaRef.current.playbackRate = preferred; }
  }, [prefs.settings.playbackRate, reader.category]);

  const audioWork = useAsync(
    (signal) =>
      mediaKind === 'voice' && reader.source && reader.workId
        ? api.work(reader.source, reader.workId, signal)
        : Promise.resolve(undefined),
    [mediaKind, reader.source, reader.workId],
  );
  const voice = mediaKind === 'voice';
  const audio = voice && reader.nodeType !== 'video';
  const [tracks, setTracks] = useState<{ previous?: string; next?: string }>({});
  const playback = mediaKind === 'voice' || mediaKind === 'video';
  const [controlError, setControlError] = useState('');
  const canFullscreen = document.fullscreenEnabled !== false && typeof document.documentElement.requestFullscreen === 'function';
  const displayControl = (name: string, action: () => Promise<unknown>) => {
    setControlError('');
    const failed = (error: unknown) =>
      setControlError(
        name +
          t('不可用：') +
          errorMessage(error) +
          (playback ? t('。普通播放器仍可继续使用。') : t('。当前阅读布局仍可继续使用。')),
      );
    try {
      void action().catch(failed);
    } catch (error) {
      failed(error);
    }
  };
  const controlNotice = controlError ? (
    <StatusMessage tone="warning" title={t('显示控制不可用')}>
      {controlError}
      <button className="chip" onClick={() => setControlError('')}>
        {t('关闭显示提示')}
      </button>
    </StatusMessage>
  ) : null;

  const [subtitleError, setSubtitleError] = useState('');
  const [subtitleAttempt, setSubtitleAttempt] = useState(0);
  const [subtitleIndex, setSubtitleIndex] = useState(() => {
    const language = getLanguage().toLowerCase();
    const options = reader.subtitles ?? [];
    const languages = options.map((track) => typeof track.language === 'string' ? track.language.toLowerCase() : '');
    const exact = languages.indexOf(language);
    if (exact >= 0) return exact;
    const primary = language.split('-')[0];
    return Math.max(0, languages.findIndex((value) => value.split('-')[0] === primary));
  });
  const [cueText, setCueText] = useState('');
  const [cueList, setCueList] = useState<Array<{ startTime: number; endTime: number; text: string }>>([]);
  const [activeCueIdx, setActiveCueIdx] = useState(-1);

  const retrySubtitle = () => {
    setSubtitleError('');
    setSubtitleAttempt((value) => value + 1);
  };

  useEffect(() => { setSubtitleError(''); }, [subtitleIndex]);

  // Both the browser's own controls and the custom menu change TextTrack.mode.
  // Match DOM tracks by identity: streams can also add metadata and in-band captions.
  useEffect(() => {
    const video = mediaRef.current;
    if (!(video instanceof HTMLVideoElement) || !reader.subtitles?.length) return;
    const sync = () => {
      const entries = Array.from(video.querySelectorAll('track'));
      const showing = entries.findIndex((entry) => entry.track.mode === 'showing');
      setSubtitleIndex(showing);
    };
    video.textTracks.addEventListener('change', sync);
    return () => video.textTracks.removeEventListener('change', sync);
  }, [token, mediaError, reader.subtitles]);

  useEffect(() => {
    if (!audio) return;
    const media = mediaRef.current;
    if (!media) return;
    const observed = new Set<TextTrack>();
    const syncCues = () => {
      const selected = media.querySelectorAll('track')[subtitleIndex]?.track;
      const all = Array.from(selected?.cues ?? []).map((item) => ({
        startTime: item.startTime,
        endTime: item.endTime,
        text: 'text' in item ? String((item as VTTCue).text) : '',
      }));
      setCueList(all);
      const activeText = Array.from(selected?.activeCues ?? [])
        .map((item) => ('text' in item ? String((item as VTTCue).text) : ''))
        .join('\n');
      // An overlapping previous line may still be visible when the next one starts.
      let activeIdx = all.length - 1;
      while (activeIdx >= 0 && !(media.currentTime >= all[activeIdx]!.startTime &&
        media.currentTime < all[activeIdx]!.endTime)) --activeIdx;
      setActiveCueIdx(activeIdx);
      setCueText(activeText || all[activeIdx]?.text || '');
    };
    const configure = () => {
      media.querySelectorAll('track').forEach(({ track }, index) => {
        track.mode = index === subtitleIndex ? 'hidden' : 'disabled';
        if (!observed.has(track)) {
          observed.add(track);
          track.addEventListener('cuechange', syncCues);
        }
      });
      syncCues();
    };
    media.addEventListener('load', syncCues, true);
    media.textTracks.addEventListener('addtrack', configure);
    media.addEventListener('loadedmetadata', configure);
    media.addEventListener('loadeddata', configure);
    configure();
    return () => {
      media.removeEventListener('load', syncCues, true);
      media.textTracks.removeEventListener('addtrack', configure);
      media.removeEventListener('loadedmetadata', configure);
      media.removeEventListener('loadeddata', configure);
      observed.forEach((track) => track.removeEventListener('cuechange', syncCues));
    };
  }, [audio, token, subtitleIndex, subtitleAttempt]);

  const subtitleTracks = (reader.subtitles ?? []).map((track, index) => (
    <AuthorizedTrack
      key={track.mediaAuthorization.authorizationId}
      track={track}
      selected={index === subtitleIndex}
      generation={subtitleAttempt}
      onFailure={setSubtitleError}
    />
  ));

  const currentRate = useRef(rate);
  currentRate.current = rate;
  const attachMedia = useCallback(
    (element: HTMLMediaElement | null) => {
      mediaRef.current = element;
      if (element) { element.defaultPlaybackRate = currentRate.current; element.playbackRate = currentRate.current; }
      setMedia(element);
    },
    [setMedia],
  );
  const mediaFailure = useRef(setMediaError);
  mediaFailure.current = setMediaError;

  useEffect(() => {
    const media = mediaRef.current;
    if (!playback || !media) return;
    let release: (() => void) | undefined;
    const attach = () => {
      release = ownMediaControls({
        play: () => void media.play().catch(() => {}),
        pause: () => media.pause(),
        ...(reader.category !== 'live' && {
          seekbackward: () => { media.currentTime = Math.max(0, media.currentTime - 10); },
          seekforward: () => { media.currentTime += 10; },
        }),
      });
    };
    if (!media.paused) attach();
    media.addEventListener('play',attach);
    return () => {
      media.removeEventListener('play',attach);
      release?.();
    };
  }, [playback, token, mediaKind, reader.category]);

  /* Direct format-hinted attachment: eliminates blocking HEAD probe when `format` is already known! */
  useEffect(() => {
    if (!playback || !token) return;
    const media = mediaRef.current;
    if (!media) return;
    const abort = new AbortController();
    let live = true;
    let destroy: (() => void) | undefined;
    const source = mediaUrl(token);
    const effectiveFormat = formatHint ?? reader.format;

    void (async () => {
      let isHls = effectiveFormat === 'hls' || /m3u8|mpegurl/i.test(effectiveFormat ?? '');
      if (!effectiveFormat) {
        const response = await fetch(source, { method: 'HEAD', credentials: 'include', signal: abort.signal });
        if (!response.ok) {
          throw new Error(
            t(response.status === 401 || response.status === 403 ? '播放权限验证失败，请重新加载。' : '播放内容加载失败，请重试。'),
          );
        }
        isHls = /mpegurl/i.test(response.headers.get('content-type') ?? '');
      }
      if (!live) return;
      if (isHls && media.canPlayType('application/vnd.apple.mpegurl') !== 'probably') {
        const { attachHls } = await loadHls();
        if (!live) return;
        destroy = attachHls(media, source, (message) => mediaFailure.current(message));
      } else {
        media.src = source;
      }
    })().catch((error) => {
      if (live && !abort.signal.aborted) mediaFailure.current(errorMessage(error));
    });

    return () => {
      live = false;
      abort.abort();
      destroy?.();
      media.removeAttribute('src');
      media.load();
    };
  }, [playback, token, formatHint, reader.format]);

  const onMediaError = () => setMediaError(t('媒体加载失败，请重试播放。'));
  const fullscreen = () => {
    const target = mediaRef.current?.requestFullscreen ? mediaRef.current : document.documentElement;
    if (typeof target.requestFullscreen !== 'function') {
      setControlError(t('浏览器未提供全屏，当前内容仍可正常使用。'));
      return;
    }
    displayControl(t('全屏'), () => target.requestFullscreen());
  };

  if (playback) {
    return (
      <div className="media-stage">
        {prefs.error ? <p role="status">{prefs.error}</p> : null}
        {controlNotice}
        <MediaSurface
          active={active}
          live={reader.category === 'live'}
          audio={audio}
          audioHeading={!embedded}
          adjacent={tracks}
          subtitleFailure={!audio && subtitleError ? { message: subtitleError, retry: retrySubtitle } : undefined}
          directory={audio && navigate && !embedded && reader.category !== 'live' ? (
            <ReaderNavigation source={reader.source} workId={reader.workId} chapterId={reader.chapterId}
              voice directoryOnly onAdjacent={setTracks} />
          ) : undefined}
          title={reader.workTitle || reader.title}
          subtitle={reader.title}
          artwork={
            audioWork.data?.coverAuthorization ? (
              <CoverImage authorization={audioWork.data.coverAuthorization} alt={audioWork.data.title} allowUnblur sourceBlurred={audioWork.data.coverBlurred} />
            ) : undefined
          }
          settings={
            <>
              <div className="reader-controls">
                {!audio && reader.category !== 'live' && reader.danmakuAvailable && token &&
                  <button className="chip" aria-pressed={timed} onClick={() => setTimed(!timed)}>{t('弹幕')}</button>}
                {reader.category !== 'live' && <label>
                  {t('播放速度')}
                  <select
                    aria-label={t('播放速度')}
                    value={rate}
                    onChange={(event) => {
                      const value = Number(event.target.value);
                      setRate(value);
                      void prefs.save({ playbackRate: value });
                      if (mediaRef.current) mediaRef.current.playbackRate = value;
                    }}
                  >
                    {[0.5, 1, 1.25, 1.5, 2].map((value) => (
                      <option key={value} value={value}>
                        {value}×
                      </option>
                    ))}
                  </select>
                </label>}
                {!audio &&
                token &&
                !mediaError &&
                document.pictureInPictureEnabled &&
                typeof HTMLVideoElement.prototype.requestPictureInPicture === 'function' ? (
                  <button
                    className="chip"
                    onClick={() => {
                      const video = mediaRef.current as HTMLVideoElement | null;
                      if (video) displayControl(t('画中画'), () => video.requestPictureInPicture());
                    }}
                  >
                    {t('画中画')}
                  </button>
                ) : null}
              </div>
              {episodes}
              {playbackOptions}
            </>
          }
        >
          {mediaError ? (
            <StatusMessage tone="danger" title={t('媒体加载失败')}>
              {mediaError !== t('媒体加载失败，请重试播放。') && mediaError}
              <button className="chip" onClick={mediaError === playerModuleError() ? () => window.location.reload() : onRetry}>
                {mediaError === playerModuleError() ? t('刷新页面') : t('重试播放')}
              </button>
            </StatusMessage>
          ) : token ? (
            audio ? (
              <audio ref={attachMedia} controls preload="metadata" aria-label={t('作品音频播放器')} onError={onMediaError}>
                {subtitleTracks}
              </audio>
            ) : (
              <>
              <video ref={attachMedia} controls preload="metadata" playsInline aria-label={t('作品视频播放器')} onError={onMediaError}>
                {subtitleTracks}
              </video>
              {timed && reader.danmakuAvailable && <TimedMessages reader={reader} media={mediaRef} />}
              </>
            )
          ) : (
            <StatusMessage title={t('正在加载播放内容')}>{t('正在准备播放，请稍候。')}</StatusMessage>
          )}
        </MediaSurface>

        <div className="media-caption" hidden={audio}>
          <h1>{reader.workTitle ? <DiscoveryTitle source={reader.source} text={reader.workTitle} /> : (audio ? t('音声播放器') : t('视频播放器'))}</h1>
          {reader.title && reader.title.trim() !== reader.workTitle?.trim() ? <p>{reader.title}</p> : null}
        </div>
        {audio && subtitleError ? (
          <StatusMessage tone="warning" title={t('部分字幕不可用')}>
            <bdi>{subtitleError}</bdi>
            <button
              className="chip"
              onClick={(event) => {
                event.currentTarget.closest('.media-stage')?.querySelector<HTMLSelectElement>('.audio-subtitles select')?.focus();
                retrySubtitle();
              }}
            >
              {t('重新加载字幕')}
            </button>
          </StatusMessage>
        ) : null}

        {voice && navigate && <VoiceTimeline reader={reader} media={mediaRef} navigate={navigate} cues={cueList} token={token}/>}
        {audio && reader.subtitles?.length ? (
          <section className="audio-subtitles" aria-label={t('音声字幕')}>
            <div className="action-row" style={{ marginBottom: 8 }}>
              <label>
                {t('字幕轨道')}
                <select
                  aria-label={t('音声字幕轨道')}
                  value={subtitleIndex}
                  onChange={(event) => setSubtitleIndex(Number(event.target.value))}
                >
                  {reader.subtitles.map((track, index) => (
                    <option key={index} value={index} dir="auto">
                      {track.label}
                    </option>
                  ))}
                </select>
              </label>
            </div>
            <p>{cueText || t('当前时间没有字幕')}</p>
            {cueText && prefs.settings.contentTranslationEnabled ? <TranslateText text={cueText} /> : null}
            {cueList.length > 0 ? (
              <CueTimeline cueList={cueList} activeCueIdx={activeCueIdx} seek={time => {
                if (mediaRef.current) mediaRef.current.currentTime = time;
              }} />
            ) : null}
          </section>
        ) : null}
      </div>
    );
  }

  if (pages.length) {
    return (
      <ImageReaderLayout
        key={JSON.stringify([reader.source,reader.workId,reader.chapterId])} source={reader.source} workId={reader.workId}
        count={pages.length}
        pageTransform={index => pages[index]?.transform}
        title={reader.workTitle + ' · ' + reader.title}
        initialPage={initialPage}
        onPageChange={onPageChange}
        notice={controlNotice}
        controls={
          canFullscreen ? (
            <button className="chip" onClick={fullscreen}>
              {t('全屏')}
            </button>
          ) : null
        }
        chapterFooter={chapterFooter}
        renderPage={(index, active, cropMargins, report) => {
          const item = pages[index]!;
          return (
            <AuthorizedImage
              key={item.mediaAuthorization.resourceKey}
              onRendered={aspect => report(index, aspect)}
              authorization={item.mediaAuthorization}
              transform={item.transform}
              cropMargins={cropMargins}
              width={item.width}
              height={item.height}
              alt={item.alt ?? t('漫画页面')}
              retryGeneration={retryGeneration}
              active={active}
              controlled
            />
          );
        }}
      />
    );
  }

  return (
    <article className="text-reader">
      <h1>{reader.title ?? t('阅读内容')}</h1>
      {reader.content ? (
        <p className="chapter-text">{reader.content}</p>
      ) : (
        <StatusMessage tone="warning" title={t('没有可用内容')}>
          {t('来源没有返回可阅读或播放的内容。')}
        </StatusMessage>
      )}
    </article>
  );
}

type ReaderProps = {
  mode: 'read' | 'watch';
  parts: string[];
  navigate: (to: string, replace?: boolean) => void;
  embedded?: boolean;
  active?: boolean;
  requestedPage?: number;
  direct?: OfflineContent;
};

type LocalNavigation = ChapterNavigation & Partial<Pick<ReaderPayload, 'workTitle'|'category'|'title'|'nodeType'|'mediaKind'>>;
type ChapterData = ReaderPayload & {localNavigation?: LocalNavigation};

async function localChapter(content: OfflineContent, signal: AbortSignal): Promise<ChapterData> {
  const {source, workId, chapterId} = content;
  // Only ask the local catalog. A detached download remains readable without a catalog row.
  const nav = await request<LocalNavigation>(navigationPath(source,workId,chapterId)+'?offline=true',{signal})
    .catch((error): LocalNavigation => {
      if (signal.aborted || error instanceof ApiError && [401,403,423].includes(error.status)) throw error;
      return {previous:null,next:null,items:[],page:{nextCursor:null}};
    });
  const voice = (nav.mediaKind === 'voice' || content.mediaKind === 'voice') && content.mediaUrl;
  return {
    source, workId, chapterId, title:content.title ?? nav.title ?? chapterId, workTitle:content.workTitle ?? nav.workTitle ?? workId,
    category:nav.category ?? '', mediaKind:voice ? 'voice' : content.mediaKind,
    nodeType:nav.nodeType ?? (voice && (content.mediaKind === 'video' || content.files.some(f=>f.kind==='video')) ? 'video' : undefined),
    readState:'reading', version:content.version ?? 0, duration:content.duration ?? null, videoPosition:content.videoPosition ?? null,
    pageProgress:content.pageProgress ?? null, paragraphs:content.paragraphs, textOffset:content.textOffset,
    textLength:content.paragraphs?.join('\n\n').length, offlineContent:content, localNavigation:nav,
  };
}

export function OfflinePage({taskId,navigate}: {taskId:string; navigate:ReaderProps['navigate']}) {
  const resume = useRef<string | undefined>(undefined);
  return <PlaybackSession><div className="watch-host">
    <OfflineDocument key={taskId} taskId={taskId} render={content =>
      <ReaderChapter direct={content} mode={content.mediaUrl ? 'watch' : 'read'} resume={resume}
        parts={[content.source,content.workId,content.chapterId].map(encodeURIComponent)} navigate={navigate} />
    } />
  </div></PlaybackSession>;
}

export function ReaderPage(props: ReaderProps) {
  // Keep the fullscreen element mounted while each chapter gets its own progress and media lifecycle.
  const resume = useRef<string | undefined>(undefined);
  const prepared = useRef<PreparedEpisode | undefined>(undefined);
  useEffect(() => {
    const clear = () => { prepared.current = undefined; };
    const events = ['hp:session-rotated', 'hp:app-locked', 'hp:unauthorized', 'hp:browse-invalidated'];
    for (const name of events) window.addEventListener(name, clear);
    return () => { for (const name of events) window.removeEventListener(name, clear); };
  }, []);
  if (props.embedded || props.mode !== 'watch') return <ReaderChapter {...props} />;
  return <PlaybackSession><div className="watch-host">
    <ReaderChapter key={JSON.stringify(props.parts)} {...props} resume={resume} prepared={prepared} />
  </div></PlaybackSession>;
}

type PreparedEpisode = {href: string; created: number; reader: ReaderPayload};

function ReaderChapter({
  mode, parts, navigate, direct, embedded = false, active = true, requestedPage = 0, resume, prepared,
}: ReaderProps & {resume?: {current: string | undefined}; prepared?: {current: PreparedEpisode | undefined}}) {
  const source = decodeURIComponent(parts[0] ?? '');
  const workId = decodeURIComponent(parts[1] ?? '');
  const chapterId = decodeURIComponent(parts[2] ?? '');
  const [adjacent, setAdjacent] = useState<{previous?:string;next?:string}>({});
  const [attempt, setAttempt] = useState(0);
  const progressKey = chapterIdentityKey({ source, workId, chapterId });
  const [revealedChapter, setRevealedChapter] = useState<string>();
  const showBlocked = revealedChapter === progressKey;
  useEffect(() => setRevealedChapter(undefined), [progressKey]);
  const [failedLocal, setFailedLocal] = useState<string>();
  const [noticeDismissed, setNoticeDismissed] = useState(false);
  const onlineOnly = failedLocal === progressKey;
  const fallback = useCallback(() => setFailedLocal(progressKey), [progressKey]);
  useEffect(() => {
    setNoticeDismissed(false);
    setFailedLocal(undefined);
  }, [progressKey]);
  const shared = useSharedState();
  const prefs = usePreferences();
  const session = usePlaybackSession();
  const state = useAsync<ChapterData>(
    (signal) => {
      if (direct) return localChapter(direct,signal);
      const preview = prepared?.current;
      if (prepared) prepared.current = undefined;
      if (preview && !attempt && !shared.incognito && !onlineOnly && !showBlocked &&
          preview.href === location.pathname && Date.now() - preview.created < 60_000) {
        return Promise.resolve(preview.reader);
      }
      return api.reader(source, workId, chapterId, signal, showBlocked, !onlineOnly);
    },
    [source, workId, chapterId, attempt, showBlocked, onlineOnly],
    (value) => {
      if (value.webPlayer) void api.webPlayerControl(value.webPlayer.controlUrl, { action: 'close' }, true).catch(() => undefined);
    },
  );

  useEffect(() => {
    const refresh = () => setAttempt((value) => value + 1);
    window.addEventListener('hp:session-rotated', refresh);
    return () => window.removeEventListener('hp:session-rotated', refresh);
  }, []);

  const [media, setMedia] = useState<HTMLMediaElement | null>(null);
  const [token, setToken] = useState<string>();
  const [tokenAttempt, setTokenAttempt] = useState(0);
  const [mediaError, setMediaError] = useState<string>();
  const [saveError, setSaveError] = useState<string>();
  const [localPage, setLocalPage] = useState<{ key: string; page: number; finished?: boolean }>();
  const [selectedMedia, setSelectedMedia] = useState<{ auth: MediaTokenRequest; format?: string }>();

  const pageCount = state.data?.offlineContent?.blocks?.length ?? state.data?.blocks?.length ?? state.data?.pages?.length ?? 0;
  const previewIndex = Number.isSafeInteger(requestedPage) && requestedPage > 0 && pageCount
    ? Math.min(requestedPage, pageCount) - 1
    : undefined;
  const initialPage = localPage?.key === progressKey ? localPage.page
    : previewIndex ?? Math.max(0, Math.min(pageCount - 1, state.data?.pageProgress ?? 0));

  const queue = useRef(Promise.resolve());
  const progressVersions = useRef(new Map<string, number>());
  useEffect(() => {
    if (state.data?.version) progressVersions.current.set(progressKey, state.data.version);
  }, [progressKey, state.data?.version]);

  const fromStart = useRef(resume?.current === 'start:' + location.pathname);
  const resumePosition = useRef<number | undefined>(undefined);
  const resumePaused = useRef<boolean | undefined>(fromStart.current || resume?.current === window.location.pathname ? false : undefined);
  useEffect(() => { if (resume) resume.current = undefined; }, [resume]);
  const [playbackNotice, setPlaybackNotice] = useState('');
  useEffect(() => {
    resumePosition.current = undefined;
    setSelectedMedia(undefined);
  }, [source, workId, chapterId]);

  const authorEpoch = new URLSearchParams(window.location.search).get('authorEpoch');
  const persist = useCallback(
    (progress: ProgressState) => {
      if (progress.page === undefined) resumePosition.current = progress.position;
      if (!active || shared.incognito || state.data?.category === 'live') return;
      const identity = { source, workId, chapterId };
      const data =
        progress.page !== undefined
          ? { page: progress.page, comicFinished: progress.comicFinished, pageCount: state.data?.offlineContent?.blocks?.length ?? state.data?.blocks?.length ?? state.data?.pages?.length }
          : { position: progress.position, duration: progress.duration };
      queue.current = queue.current.catch(() => undefined).then(async () => {
        try {
          const saved = await api.saveHistory(identity.source, identity.workId, identity.chapterId, {
            ...data, ...(authorEpoch===null?{}:{authorEpoch}),
            version: progressVersions.current.get(progressKey),
          });
          if (saved.saved) progressVersions.current.set(progressKey, saved.version);
          setSaveError(undefined);
        } catch (error) {
          if (
            error instanceof ApiError &&
            error.status === 409 &&
            typeof (error.details as { version?: number } | undefined)?.version === 'number'
          ) {
            progressVersions.current.set(progressKey, (error.details as { version: number }).version);
          }
          setSaveError(t('进度保存失败：') + errorMessage(error));
        }
      });
    },
    [active, source, workId, chapterId, progressKey, mode, authorEpoch, shared.incognito, state.data?.category, state.data?.offlineContent?.blocks?.length, state.data?.blocks?.length, state.data?.pages?.length],
  );

  const pageSave = useRef<{ page: number; finished?: boolean; save: () => void } | undefined>(undefined);
  const pageTimer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const flushPage = useCallback(() => {
    if (pageTimer.current) clearTimeout(pageTimer.current);
    pageTimer.current = undefined;
    const pending = pageSave.current;
    pageSave.current = undefined;
    pending?.save();
  }, []);
  const savePage = useCallback(
    (page: number, finished?: boolean) => {
      setLocalPage({ key: progressKey, page, finished });
      if (pageSave.current?.page === page && (!finished || pageSave.current.finished)) return;
      pageSave.current = { page, finished, save: () => persist({ page, comicFinished: finished, position: 0, updatedAt: Date.now() }) };
      if (pageTimer.current) clearTimeout(pageTimer.current);
      if (finished) flushPage();
      else pageTimer.current = setTimeout(flushPage, 1000);
    },
    [persist, progressKey, flushPage],
  );

  const openedPreview = useRef<string | undefined>(undefined);
  useEffect(() => {
    if (!active || previewIndex === undefined) return;
    const target = JSON.stringify([progressKey, previewIndex]);
    if (openedPreview.current === target) return;
    openedPreview.current = target;
    savePage(previewIndex, state.data?.pages?.length ? false : undefined);
  }, [active, previewIndex, progressKey, savePage, state.data?.pages?.length]);

  useEffect(() => {
    const hidden = () => {
      if (document.hidden) flushPage();
    };
    document.addEventListener('visibilitychange', hidden);
    window.addEventListener('pagehide', flushPage);
    return () => {
      flushPage();
      document.removeEventListener('visibilitychange', hidden);
      window.removeEventListener('pagehide', flushPage);
    };
  }, [progressKey, flushPage]);

  const [localCues, setLocalCues] = useState<Array<{startTime:number;endTime:number;text:string}>>([]);
  const offlineMedia = useRef<HTMLMediaElement | null>(null);
  offlineMedia.current = media;
  useSessionSound(media, active);
  useMediaLifecycle(active && !state.data?.offlineContent ? media : null, progressKey, persist);
  const voiceBackground = !shared.incognito && prefs.settings.voiceBackgroundPlayback === true;
  useEffect(() => {
    if (!media || state.data?.mediaKind !== 'voice' || voiceBackground) return;
    const hidden = () => { if (document.hidden) media.pause(); };
    hidden();
    document.addEventListener('visibilitychange', hidden);
    media.addEventListener('play', hidden);
    return () => {
      document.removeEventListener('visibilitychange', hidden);
      media.removeEventListener('play', hidden);
    };
  }, [media, state.data?.mediaKind, voiceBackground]);
  useEffect(() => {
    if (!active) media?.pause();
  }, [active, media]);

  useEffect(() => {
    if (!media) return;
    const position = fromStart.current || state.data?.category === 'live' ? undefined : resumePosition.current ?? state.data?.videoPosition;
    const restore = () => {
      fromStart.current = false;
      const jump=state.data?.mediaKind==='voice'?consumeJump(source,workId,chapterId,!!direct):undefined;
      if(jump!==undefined){
        media.currentTime = jump.position;
        resumePaused.current = jump.paused;
        if (jump.paused) media.pause();
      } else if (typeof position === 'number' && Number.isFinite(position) && position > 0 && media.currentTime === 0) {
        // Returning to an already finished clip must not immediately fire ended and skip it.
        if (!Number.isFinite(media.duration) || position < media.duration - 0.25) {
          media.currentTime = Math.min(position, Number.isFinite(media.duration) ? media.duration : position);
        }
      }
      if (resumePaused.current === false && !media.closest('[inert],[hidden]') &&
          (!document.hidden || (state.data?.mediaKind === 'voice' && voiceBackground))) {
        void media
          .play()
          .then(() => setPlaybackNotice(''))
          .catch(() => setPlaybackNotice(t('浏览器暂停了自动恢复，请点击播放器继续播放。')));
      }
    };
    if (media.readyState >= 1) restore();
    else media.addEventListener('loadedmetadata', restore, { once: true });
    return () => media.removeEventListener('loadedmetadata', restore);
  }, [embedded, media, state.data?.videoPosition, state.data?.category, token]);

  const preservePosition = useCallback(() => {
    if (media) {
      if (media.currentTime > 0) resumePosition.current = media.currentTime;
      resumePaused.current = media.paused;
    }
  }, [media]);

  const grant = useMediaGrant(selectedMedia?.auth ?? state.data?.mediaAuthorization, tokenAttempt, preservePosition);
  useEffect(() => {
    setToken(grant.token);
    setMediaError(grant.error);
  }, [grant.token, grant.error]);

  useEffect(() => {
    if (!mediaError || tokenAttempt >= 2) return;
    const timer = setTimeout(() => {
      if (media && media.currentTime > 0) resumePosition.current = media.currentTime;
      setTokenAttempt((value) => value + 1);
    }, 500 * 2 ** tokenAttempt);
    return () => clearTimeout(timer);
  }, [mediaError, tokenAttempt, media]);

  const reader = state.data;
  const novelOffset = useRef(0);
  const persistText = useCallback(
    (offset: number) => {
      novelOffset.current = offset;
      if (shared.incognito || !state.data) return;
      const key = progressKey;
      queue.current = queue.current.catch(() => undefined).then(async () => {
        try {
          const saved = await api.saveHistory(source, workId, chapterId, {
            textOffset: offset,
            textLength: state.data?.textLength,
            version: progressVersions.current.get(key),
          });
          if (saved.saved) progressVersions.current.set(key, saved.version);
          setSaveError(undefined);
        } catch (error) {
          if (error instanceof ApiError && typeof (error.details as { version?: number } | undefined)?.version === 'number') {
            progressVersions.current.set(key, (error.details as { version: number }).version);
          }
          setSaveError(t('进度保存失败：') + errorMessage(error));
        }
      });
    },
    [source, workId, chapterId, progressKey, shared.incognito, state.data],
  );

  const visited = useRef<string | undefined>(undefined);
  const recordVisit = useCallback(async () => {
    try {
      const saved = await api.saveHistory(source, workId, chapterId, { version: progressVersions.current.get(progressKey) });
      if (saved.saved) progressVersions.current.set(progressKey, saved.version);
      setSaveError(undefined);
    } catch (error) {
      setSaveError(t('网页访问记录保存失败：') + errorMessage(error));
    }
  }, [source, workId, chapterId, progressKey]);

  useEffect(() => {
    if (active && reader?.webPlayer && shared.incognito === false && reader.category !== 'live' && visited.current !== progressKey) {
      visited.current = progressKey;
      void recordVisit();
    }
  }, [reader?.webPlayer?.playerId, shared.incognito, reader?.category, progressKey, recordVisit, active]);

  const workHref = '/work/' + [source, workId].map(encodeURIComponent).join('/');
  const mediaPage = Boolean(reader && !reader.webPlayer && !reader.offlineContent && !reader.blocks &&
    (reader.mediaKind === 'voice' || reader.mediaKind === 'video'));
  const drama = !embedded && mode === 'watch' && !reader?.webPlayer && reader?.mediaKind === 'video' &&
    reader.category === 'aiDrama' && (mediaPage || !!reader.offlineContent?.mediaUrl);
  const previewNext = !direct && !reader?.offlineContent && drama && active && media && adjacent.next && !shared.incognito && !showBlocked &&
    prefs.ready && prefs.settings.dataSavingMode === 'off' && Number(prefs.settings.shortVideoPreloadCount) > 0;
  useEffect(() => {
    const href = adjacent.next;
    if (!prepared) return;
    if (!previewNext || !media || !href) {
      prepared.current = undefined;
      return;
    }
    const controller = new AbortController();
    const {signal} = controller;
    const preview = async () => {
      if (document.hidden || media.paused) return;
      try {
        // Never start a remote browser, player, history record or media stream speculatively.
        const manifest = (await api.source(source)).manifest;
        const caps = manifest?.capabilities as Record<string, unknown> | undefined;
        if (signal.aborted || !caps?.videos || caps.webVideo) return;
        const next = await api.reader(source, workId, decodeURIComponent(href.split('/').at(-1)!), signal, false, true);
        if (next.webPlayer) {
          await api.webPlayerControl(next.webPlayer.controlUrl, {action:'close'}, true);
        } else if (!signal.aborted && next.mediaAuthorization && !next.offlineContent) {
          prepared.current = {href, reader:next, created:Date.now()};
        }
      } catch { /* Selection retries through the normal reader. */ }
    };
    if (media.paused) media.addEventListener('playing', preview, {once:true, signal});
    else void preview();
    return () => controller.abort();
  }, [previewNext, media, source, workId, adjacent.next, prepared]);
  const stage = useVerticalPlayback(drama && (!!media || !!reader?.offlineContent), (direction, video, ended) => {
    const destination = direction > 0 ? adjacent.next : adjacent.previous;
    if (!destination || (ended && !session?.auto)) return;
    if (resume) resume.current = ended ? 'start:' + destination : !video.paused ? destination : undefined;
    navigate(destination, true);
  });
  useEffect(() => {
    if (drama && media && (document.fullscreenElement || document.activeElement === document.body)) {
      stage.current?.querySelector<HTMLElement>('.media-surface')?.focus({preventScroll: true});
    }
  }, [drama, media, stage]);
  const offlineTask = reader?.offlineTaskId ?? reader?.partialOfflineTaskId;
  const offlineHref = offlineTask
    ? '/offline/' + encodeURIComponent(offlineTask) + (reader?.offlineTaskId ? '' : '?incomplete=1')
    : undefined;

  return (
    <ReadingChrome active={!embedded && Boolean(reader && ['comic', 'novel'].includes(reader.mediaKind))}>
      {!embedded && !direct ? (
        <div className="reader-top" hidden={drama && session?.clean}>
          <a className="navigation-link" href={workHref} onClick={(event) => navigateClick(event, navigate, workHref)}>
            <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor"
              strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              <path d="M20 12H4m7-7-7 7 7 7" />
            </svg>
            <span>{t('作品详情')}</span>
          </a>
          <div className={mediaPage || reader?.mediaKind === 'article' ? 'action-row media-work-actions' : 'action-row'}>
            {reader && (reader.mediaKind === 'article' || reader.blocks || reader.offlineContent?.blocks || (mediaPage && reader.category !== 'live')) ? (
              <>
                <FavoriteButton
                  key={progressKey}
                  work={{ source, workId, title: reader.workTitle || reader.title || workId }}
                  navigate={navigate}
                  className="chip"
                />
                <MediaDownloadButton
                  source={source}
                  workId={workId}
                  chapterId={chapterId}
                  mediaKind={mediaPage && reader.mediaKind === 'voice' ? 'voice' : mediaPage ? 'video' : 'article'}
                  navigate={navigate}
                />
              </>
            ) : null}
            {reader?.offlineContent ? (
              <span className="status-text">{t('本地离线')}</span>
            ) : offlineHref ? (
              <a
                className="chip"
                href={offlineHref}
                onClick={(e) => navigateClick(e, navigate, offlineHref)}
              >
                {reader?.offlineTaskId ? t('使用离线文件打开') : t('边下边读（离线缓存）')}
              </a>
            ) : null}
            {shared.incognito && <span>{t('无痕浏览，不保存进度')}</span>}
          </div>
        </div>
      ) : null}

      {reader && (reader.offlineFallback || onlineOnly) && !noticeDismissed ? (
        <div role="status" className="action-row">
          {t('本地离线文件不可用，已自动切换在线源')}
          <button className="chip" onClick={() => setNoticeDismissed(true)}>{t('关闭')}</button>
        </div>
      ) : null}
      {saveError ? (
        <StatusMessage tone="danger" title={t('进度尚未保存')}>
          {saveError}
          <button
            className="chip"
            onClick={() =>
              reader?.webPlayer
                ? void recordVisit()
                : reader?.mediaKind === 'novel'
                  ? persistText(novelOffset.current)
                  : persist(
                      media
                        ? {
                            position: media.currentTime,
                            duration: Number.isFinite(media.duration) ? media.duration : undefined,
                            updatedAt: Date.now(),
                          }
                        : { page: initialPage, position: 0, updatedAt: Date.now(),
                            comicFinished: reader?.pages?.length ? localPage?.key === progressKey && localPage.finished === true : undefined },
                    )
            }
          >
            {t('重试保存')}
          </button>
        </StatusMessage>
      ) : null}

      {showBlocked ? (
        <button className="chip" onClick={() => setRevealedChapter(undefined)}>{t('恢复屏蔽')}</button>
      ) : state.error instanceof ApiError && state.error.code === 'BLOCKED' ? (
        <button className="chip" onClick={() => setRevealedChapter(progressKey)}>
          {t('临时显示此章节')}
        </button>
      ) : null}

      <StateView loading={state.loading} error={state.error} empty={false}>
        {reader && !reader.webPlayer && !['video', 'voice', 'article'].includes(reader.mediaKind) && !(reader.blocks || reader.offlineContent?.blocks) && !embedded ? (
          <ReaderNavigation offline={reader.localNavigation} source={source} workId={workId} chapterId={chapterId}
            onAdjacent={reader.mediaKind==='novel' ? setAdjacent : undefined} />
        ) : null}
        {session && !embedded && reader?.mediaKind === 'video' && !reader.webPlayer && reader.category !== 'live' &&
          (adjacent.next || adjacent.previous) && <div className="action-row episode-options">
            <label><input type="checkbox" checked={session.auto} onChange={e=>session.setAuto(e.currentTarget.checked)} />{t('自动连播')}</label>
            {drama && <button className="chip" onClick={()=>session.setClean(!session.clean)}>{t(session.clean?'带信息':'仅视频')}</button>}
          </div>}
        <section ref={stage} data-clean={drama && session?.clean || undefined} onEndedCapture={event => {
          if (!session?.auto || drama || embedded || !active || !media || event.target !== media || !adjacent.next ||
              reader?.mediaKind !== 'video' || reader.category === 'live' || document.hidden ||
              media.closest('[hidden],[inert]') || document.querySelector('dialog[open]')) return;
          if (resume) resume.current = 'start:' + adjacent.next;
          navigate(adjacent.next, true);
        }} data-vertical-playback={drama || undefined} className={'reader-canvas reader-kind-' + (reader?.mediaKind ?? 'loading')}>
          {playbackNotice ? <p role="status">{playbackNotice}</p> : null}
          {reader?.webPlayer ? (
            <ControlledWebPlayer live={reader.category === 'live'} key={reader.webPlayer.playerId} player={reader.webPlayer} onRetry={() => setAttempt((value) => value + 1)} />
          ) : reader?.mediaKind === 'novel' ? (
            <NovelReader reader={reader} initialOffset={reader.textOffset ?? 0} onOffsetChange={persistText}
              adjacent={adjacent} navigate={navigate} />
          ) : reader?.blocks || reader?.offlineContent?.blocks ? (
            <ArticleContent
              visible={active}
              onFailure={direct ? undefined : fallback}
              reader={reader}
              initialPage={initialPage}
              onPageChange={savePage}
              navigate={navigate}
              showBlocked={showBlocked}
            />
          ) : reader?.offlineContent ? (
            <>
              <OfflineReader key={progressKey} video={reader.nodeType === 'video'} onMedia={setMedia}
                content={reader.offlineContent} active={active} requestedPage={requestedPage} onFailure={direct ? undefined : fallback} />
              {media && <OfflineCaptions cues={localCues} files={reader.offlineContent.files} media={media} onCues={setLocalCues} />}
              {media && reader.mediaKind === 'voice' &&
                <VoiceTimeline offline={!!direct} reader={reader} media={offlineMedia} navigate={navigate} cues={localCues} />}
            </>
          ) : reader ? (
            <ReaderContent
              navigate={navigate}
              active={active}
              embedded={embedded}
              key={chapterIdentityKey({ source, workId, chapterId })}
              reader={reader}
              mediaKind={reader.mediaKind}
              formatHint={selectedMedia?.format ?? reader.format}
              episodes={!embedded && reader.mediaKind === 'video' && reader.category !== 'live' && !mediaError
                ? <div hidden={drama && session?.clean}><ReaderNavigation source={source} workId={workId} chapterId={chapterId} video onAdjacent={setAdjacent} /></div> : undefined}
              playbackOptions={
                reader.mediaAuthorization &&
                ['video', 'voice'].includes(reader.mediaKind) &&
                (!reader.nodeType || ['audio', 'video'].includes(reader.nodeType)) ? (
                  <MediaChoices
                    audio={reader.nodeType === 'audio' || (reader.mediaKind === 'voice' && !reader.nodeType)}
                    source={source}
                    workId={workId}
                    chapterId={chapterId}
                    initialItems={reader.mediaChoices}
                    failed={mediaError}
                    onSelect={(auth, fmt) => {
                      preservePosition();
                      setMediaError(undefined);
                      setSelectedMedia({ auth, format: fmt });
                      setTokenAttempt(0);
                    }}
                  />
                ) : null
              }
              token={token}
              mediaError={mediaError}
              initialPage={initialPage}
              retryGeneration={tokenAttempt}
              setMedia={setMedia}
              setMediaError={setMediaError}
              onPageChange={savePage}
              onRetry={() => {
                preservePosition();
                setToken(undefined);
                setMediaError(undefined);
                setSelectedMedia(undefined);
                setTokenAttempt(0);
                setAttempt((value) => value + 1);
              }}
              chapterFooter={
                !embedded && reader.mediaKind === 'comic' ? (
                  <div className="chapter-footer">
                    <ReaderNavigation footer source={source} workId={workId} chapterId={chapterId} />
                  </div>
                ) : undefined
              }
            />
          ) : null}
        </section>
        {reader && reader.category !== 'live' && !embedded && ((reader.mediaKind === 'voice' && (!mediaPage || reader.nodeType === 'video')) ||
          (reader.mediaKind === 'video' && (reader.webPlayer || reader.offlineContent || mediaError || !reader.mediaAuthorization)) ||
          (reader.offlineContent && reader.mediaKind === 'comic')) ? (
          <div className="chapter-footer" hidden={drama && session?.clean}>
            <ReaderNavigation offline={reader.localNavigation} footer onAdjacent={setAdjacent} source={source} workId={workId} chapterId={chapterId} video={reader.mediaKind === 'video'} voice={reader.mediaKind === 'voice'} />
          </div>
        ) : null}
        {reader?.category === 'live' ? (
          <div className="live-tools">
            {reader.mediaAuthorization ? <RecordingControls source={source} workId={workId} chapterId={chapterId} /> : null}
            {reader.liveChatAvailable ? <LiveChat source={source} workId={workId} /> : null}
          </div>
        ) : null}
      </StateView>
    </ReadingChrome>
  );
}
