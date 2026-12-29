import { uuid } from './uuid.js';
import { memo, useEffect, useRef, useState } from 'react';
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
  const [fallbackToken, setFallbackToken] = useState<string>();
  const [error, setError] = useState<string>();
  const [unblurred, setUnblurred] = useState(false);
  const version = () => cacheVersion + ':' + (sourceVersions.get(authorization.source) ?? 0);
  const [buster, setBuster] = useState(version);

  useEffect(() => {
    const listener = (source?: string) => {
      if (!source || source === authorization.source) {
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
    if (renewing) return;
    setError(undefined);
    setFallbackToken(undefined);
    if (direct) return;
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
  }, [direct, eager, current.authorizationId, current.resourceKey, attempt, buster]);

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
      data-unblurred={unblurred ? 'true' : undefined}
    >
      {error ? (
        <div className="image-error" role="status">
          <span>{error}</span>
          <button
            type="button"
            className="chip"
            onClick={(e) => {
              e.preventDefault();
              e.stopPropagation();
              setError(undefined);
              if (workId) setRenewing(true);
              setAttempt((n) => n + 1);
            }}
          >
            {retryLabel}
          </button>
          {openOnError && resolvedSrc ? <a href={resolvedSrc} target="_blank" rel="noreferrer">{t('查看图片')}</a> : null}
        </div>
      ) : resolvedSrc && !renewing ? (
        <>
          <img
            src={resolvedSrc}
            alt={alt}
            loading={eager ? 'eager' : 'lazy'}
            decoding="async"
            onError={() => {
              if (workId && !attempt && !renewed) setRenewing(true);
              else setError(t('图片加载失败，请重试。'));
            }}
          />
          {allowUnblur && coverBlur ? (
            <button
              type="button"
              className="cover-unblur-btn"
              onClick={(e) => {
                e.preventDefault();
                e.stopPropagation();
                setUnblurred((v) => !v);
              }}
            >
              {unblurred ? t('模糊') : t('清晰')}
            </button>
          ) : null}
        </>
      ) : (
        <div className="image-placeholder" aria-hidden="true" />
      )}
    </div>
  );
}
