import { uuid } from './uuid.js';
import { memo, useContext, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { ActiveRoot } from './app/app-context.js';
import { AppLocked } from './app-lock.js';
import { api, directImageUrl, mediaUrl, type MediaTokenRequest } from './api.js';
import { useSharedSelector } from './native.js';
import { t } from './i18n.js';

export type CoverScope = 'cards' | 'transient';

let cacheVersion = 0;
const refreshKey = 'hp:cover-refresh';
let coverRevision = '';
try { coverRevision = localStorage.getItem(refreshKey) ?? ''; } catch { /* 无持久存储时仅刷新当前页面。 */ }
const sourceVersions = new Map<string, number>();
const versionListeners = new Set<(source?: string) => void>();

export function configureCoverCache(_mb: number) {
  /* Server-side partitioned LRU + native HTTP ETag/Cache-Control now manages cover storage without JS Blob duplication. */
}

export function clearCoverImages(source?: string) {
  if (source) sourceVersions.set(source, (sourceVersions.get(source) ?? 0) + 1);
  else { cacheVersion++; sourceVersions.clear(); }
  versionListeners.forEach((fn) => fn(source));
}

export async function clearBrowserCoverCache() {
  if (typeof caches !== 'undefined') {
    await Promise.all([caches.delete('hentai-park-cover-cache-cards-v1'), caches.delete('hentai-park-cover-cache-v2')]);
  }
  coverRevision = uuid();
  try { localStorage.setItem(refreshKey, coverRevision); } catch { /* 当前页面仍可重新请求封面。 */ }
  clearCoverImages();
}

if (typeof window !== 'undefined') {
  window.addEventListener('hp:browse-invalidated', event => clearCoverImages((event as CustomEvent).detail?.source));
  window.addEventListener('storage', event => {
    if (event.key === refreshKey) {
      coverRevision = event.newValue ?? '';
      clearCoverImages();
    }
  });
}

// Native lazy loading delays the image GET, but not the preceding grant request.
const pendingCovers = new WeakMap<Element, () => void>();
let coverObserver: IntersectionObserver | undefined;

function loadWhenNear(element: Element | null, load: () => void) {
  if (!element || typeof IntersectionObserver === 'undefined') {
    load();
    return;
  }
  const observer = coverObserver ??= new IntersectionObserver((entries, self) => {
    for (const { target, isIntersecting } of entries) {
      if (!isIntersecting) continue;
      const start = pendingCovers.get(target);
      pendingCovers.delete(target);
      self.unobserve(target);
      start?.();
    }
  }, { rootMargin: '400px' });
  pendingCovers.set(element, load);
  observer.observe(element);
  return () => {
    observer.unobserve(element);
    pendingCovers.delete(element);
  };
}

/**
 * 1-RTT Image Component: uses deterministic `/api/v1/media/direct/:authorizationId` directly in `<img>`
 * (zero `POST /api/v1/media/tokens` preflight storm, zero JS ReadableStream/Blob duplication, native HTTP cache).
 * Falls back to `api.mediaToken` only for legacy payloads lacking `directUrl`.
 */
type CoverProps = {
  authorization: MediaTokenRequest;
  alt: string;
  className?: string;
  retryLabel?: string;
  scope?: CoverScope;
  eager?: boolean;
  allowUnblur?: boolean;
  sourceBlurred?: boolean;
  openOnError?: boolean;
};

export const CoverImage = memo(function CoverImage(props: CoverProps) {
  const {source, resourceKey, authorizationId} = props.authorization;
  return <CoverContent key={JSON.stringify([source, resourceKey, authorizationId])} {...props} />;
});

function coverWork({source, resourceKey}: MediaTokenRequest) {
  if (!resourceKey.startsWith('cover:')) return;
  try {
    const key = JSON.parse(resourceKey.slice(6));
    if (Array.isArray(key) && key.length === 2 && key[0] === source && typeof key[1] === 'string') return key[1];
  } catch { /* A transient resource has no stable work identity. */ }
}

function CoverContent({
  authorization,
  alt,
  className = '',
  retryLabel = t('重试图片'),
  scope: _scope = 'transient',
  eager = false,
  allowUnblur = false,
  sourceBlurred = false,
  openOnError = false,
}: CoverProps) {
  const coverBlur = useSharedSelector((s) => s.coverBlur);
  const container = useRef<HTMLDivElement>(null);
  const [renewed, setRenewed] = useState<MediaTokenRequest>();
  const [renewing, setRenewing] = useState(false);
  const current = renewed ?? authorization;
  const direct = directImageUrl(current);
  const workId = coverWork(authorization);
  const [attempt, setAttempt] = useState(0);
  const [loadedAttempt, setLoadedAttempt] = useState(0);
  const retryButton = useRef<HTMLButtonElement>(null);
  const focusOnLoad = useRef(false);
  const [fallbackToken, setFallbackToken] = useState<string>();
  const [error, setError] = useState<string>();
  // Keep the same button in the tab order throughout a retry, including grant renewal.
  const retrying = attempt !== loadedAttempt && !error;
  const [unblurred, setUnblurred] = useState(false);
  const active = useContext(ActiveRoot);
  const locked = useContext(AppLocked);
  // A site marking its own preview as blurred takes precedence over a temporary reveal.
  const canReveal = coverBlur && allowUnblur && !sourceBlurred;
  const revealed = unblurred && active && !locked;
  useEffect(() => {
    if (!unblurred) return;
    if (!canReveal || !active || locked) { setUnblurred(false); return; }
    const conceal = () => { if (document.hidden) setUnblurred(false); };
    document.addEventListener('visibilitychange', conceal);
    return () => document.removeEventListener('visibilitychange', conceal);
  }, [unblurred, canReveal, active, locked]);
  useLayoutEffect(() => {
    if (!focusOnLoad.current) return;
    focusOnLoad.current = false;
    if (!active || locked || document.activeElement !== document.body) return;
    const target = container.current?.closest('.preview-target')?.querySelector<HTMLElement>('.work-preview-button')
      ?? container.current?.querySelector<HTMLElement>('.cover-unblur-btn, img[tabindex]');
    target?.focus({ preventScroll: true });
  }, [loadedAttempt, active, locked]);

  const version = () => cacheVersion + ':' + (sourceVersions.get(authorization.source) ?? 0);
  const [buster, setBuster] = useState(version);

  useEffect(() => {
    const listener = (source?: string) => {
      if (!source || source === authorization.source) {
        setError(undefined);
        setBuster(version());
        setUnblurred(false);
      }
    };
    versionListeners.add(listener);
    return () => {
      versionListeners.delete(listener);
    };
  }, []);

  useEffect(() => {
    if (!renewing || !workId) return;
    const abort = new AbortController();
    void api.workCover(authorization.source, workId, abort.signal).then(grant => {
      if (abort.signal.aborted) return;
      if (grant.source !== authorization.source || grant.resourceKey !== authorization.resourceKey ||
          (!attempt && grant.authorizationId === current.authorizationId)) {
        setError(t('图片加载失败，请重试。'));
      } else {
        setRenewed(grant);
        setError(undefined);
      }
    }).catch(() => {
      if (!abort.signal.aborted) setError(t('图片加载失败，请重试。'));
    }).finally(() => { if (!abort.signal.aborted) setRenewing(false); });
    return () => abort.abort();
  }, [renewing, attempt, workId, authorization.source, authorization.resourceKey]);

  useEffect(() => {
    // A direct image can fail before effects run. Clear errors only on explicit retry or invalidation.
    if (direct || renewing) return;
    setFallbackToken(undefined);
    const abort = new AbortController();
    const stopWatching = loadWhenNear(eager ? null : container.current, () => {
      void api
        .mediaToken(current, abort.signal)
        .then((grant) => {
          if (!abort.signal.aborted) setFallbackToken(grant.token);
        })
        .catch((reason) => {
          if (!abort.signal.aborted) {
            setError(reason instanceof Error ? reason.message : t('图片加载失败，请重试。'));
          }
        });
    });
    return () => {
      stopWatching?.();
      abort.abort();
    };
  }, [direct, renewing, eager, current.authorizationId, current.resourceKey, attempt, buster]);

  const base = direct ?? (fallbackToken ? mediaUrl(fallbackToken) : undefined);
  let resolvedSrc = base;
  if (base && (coverRevision || attempt || buster)) {
    const url = new URL(base, window.location.href);
    if (coverRevision) url.searchParams.set('coverRefresh', coverRevision);
    if (buster !== '0:0') url.searchParams.set('v', String(buster));
    if (attempt) url.searchParams.set('retry', String(attempt));
    resolvedSrc = url.href;
  }

  return (
    <div
      ref={container}
      className={'authorized-image ' + className}
      data-unblurred={sourceBlurred || canReveal ? String(canReveal && revealed) : undefined}
    >
      {error || retrying ? (
        <div className="image-error" role="status">
          <span>{retrying ? t('正在加载') : error}</span>
          <button
            ref={retryButton}
            type="button"
            className="chip image-retry"
            title={retrying ? t('正在加载') : retryLabel}
            aria-label={retrying ? t('正在加载') : retryLabel}
            aria-disabled={retrying}
            onClick={(e) => {
              e.preventDefault();
              e.stopPropagation();
              if (retrying) return;
              setError(undefined);
              setFallbackToken(undefined);
              if (workId) setRenewing(true);
              setAttempt((n) => n + 1);
            }}
          >
            <svg width="21" height="21" viewBox="0 0 24 24" fill="none" stroke="currentColor"
              strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              {retrying ? <path d="M5 4h14M5 20h14M7 4v3l5 5-5 5v3m10-16v3l-5 5 5 5v3" />
                : <path d="M4 4v6h6M4 10a8 8 0 1 1 .5 5" />}
            </svg>
            <span>{retrying ? t('正在加载') : retryLabel}</span>
          </button>
          {error && openOnError && resolvedSrc ? <a href={resolvedSrc} target="_blank" rel="noreferrer">{t('查看图片')}</a> : null}
        </div>
      ) : null}
      {!error && resolvedSrc && !renewing ? (
        <>
          <img
            src={resolvedSrc}
            alt={alt}
            hidden={retrying}
            loading={eager || attempt ? 'eager' : 'lazy'}
            tabIndex={attempt && !canReveal ? -1 : undefined}
            onLoad={() => {
              if (!retrying) return;
              focusOnLoad.current = document.activeElement === retryButton.current;
              setLoadedAttempt(attempt);
            }}
            decoding="async"
            onError={() => {
              if (workId && !attempt && !renewed) setRenewing(true);
              else setError(t('图片加载失败，请重试。'));
            }}
          />
          {canReveal && !retrying ? (
            <button
              type="button"
              className="cover-unblur-btn"
              title={t(revealed ? '模糊封面' : '显示清晰封面')}
              aria-label={t(revealed ? '模糊封面' : '显示清晰封面')}
              onClick={(e) => {
                e.preventDefault();
                e.stopPropagation();
                setUnblurred((v) => !v);
              }}
            >
              <svg width="21" height="21" viewBox="0 0 24 24" fill="none" stroke="currentColor"
                strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <path d="M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12Z" />
                <circle cx="12" cy="12" r="3" />
                {revealed && <path d="m3 3 18 18" />}
              </svg>
            </button>
          ) : null}
        </>
      ) : error || retrying ? null : (
        <div className="image-placeholder" aria-hidden="true" />
      )}
    </div>
  );
}
