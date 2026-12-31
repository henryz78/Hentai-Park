import { useContext, useEffect, useRef, useState, type CSSProperties, type ReactNode } from 'react';
import { request, type ApiWork } from './api.js';
import { navigateClick } from './app/app-context.js';
import { computeBatchAspect, MediaPlaceholderIcon } from './browse-ui.js';
import { CoverImage } from './cover-image.js';
import { BookJacket } from './shared/book-jacket.js';
import { useSharedSelector } from './native.js';
import { DiscoveryTitle } from './discovery-translation.js';
import { t } from './i18n.js';
import { PreferenceSettingsContext } from './preferences.js';
import './related-works.css';

type Props = { source: string; navigate?: (href: string) => void };
type RelatedPage = { items: ApiWork[]; hasNext?: boolean; cursor?: string; page?: number; reset?: boolean };

function uniqueWorks(source: string, items: unknown) {
  const works = new Map<string, ApiWork>();
  if (Array.isArray(items)) for (const row of items) {
    const id = row?.workId ?? row?.id;
    if (typeof id !== 'string' || !id.trim() || (row.source && row.source !== source)) continue;
    const prior = works.get(id);
    if (prior) {
      prior.blocked ||= row.blocked;
      prior.coverBlurred ||= row.coverBlurred;
      prior.coverAuthorization ??= row.coverAuthorization;
    } else {
      const title = typeof row.title === 'string' && row.title.trim() ? row.title : id;
      works.set(id, {...row, source, workId: id, title});
    }
  }
  return [...works.values()].filter(work => !work.blocked);
}

export function RelatedShelf({ source, navigate, title, items, children }: Props & {
  title: string; items: unknown; children?: ReactNode;
}) {
  const prefs = useContext(PreferenceSettingsContext);
  const blur = useSharedSelector((state) => state.coverBlur);
  const works = uniqueWorks(source, items);
  if (!works.length && !children) return null;
  const aspect = computeBatchAspect(works);
  const columns = Math.min(8, Math.round(Number(prefs.gridColumns)));
  return (
    <section className="related-works">
      <h2>{title}</h2>
      {works.length > 0 && (
        <div className={'related-grid' + (aspect > 1.15 ? ' landscape' : '') + (columns > 0 ? ' fixed-columns' : '')}
          style={columns > 0 ? {'--related-columns': columns} as CSSProperties : undefined}>
          {works.map(work => {
            const href = '/work/' + [source, work.workId].map(encodeURIComponent).join('/');
            if (work.mediaKind === 'novel' && !work.coverAuthorization && !work.coverBlurred && !blur) {
              return (
                <a className="related-jacket" key={work.workId} href={href} title={work.title}
                  onClick={event => navigate && navigateClick(event, navigate, href)}>
                  <BookJacket work={work} />
                </a>
              );
            }
            return (
              <article className={'browse-cover-card media-' + work.mediaKind} key={work.workId}>
                <div className={'browse-cover-frame' + (work.coverBlurred ? ' source-blurred' : '')}
                  style={{aspectRatio: aspect}}>
                  {work.coverAuthorization
                    ? <CoverImage authorization={work.coverAuthorization} alt="" className="cover-image" retryLabel={t('重试封面')} allowUnblur sourceBlurred={work.coverBlurred}/>
                    : <MediaPlaceholderIcon mediaKind={work.mediaKind} category={work.category}/>}
                  <a
                    href={href}
                    className="browse-cover-link"
                    aria-label={t('打开作品 ') + work.title}
                    onClick={event => navigate && navigateClick(event, navigate, href)}
                  />
                </div>
                <h3 className="browse-card-title">
                  <a href={href} title={work.title} onClick={event => navigate && navigateClick(event, navigate, href)}>
                    <span><DiscoveryTitle text={work.title}/></span>
                  </a>
                </h3>
              </article>
            );
          })}
        </div>
      )}
      {children}
    </section>
  );
}

export function RelatedPanel({ source, workId, initial, remote, navigate }: Props & {
  workId: string; initial: unknown; remote: boolean;
}) {
  const [items, setItems] = useState<ApiWork[]>([]);
  const [next, setNext] = useState<{page: number; cursor?: string} | null>(remote ? {page: 1} : null);
  const [busy, setBusy] = useState(remote);
  const [error, setError] = useState('');
  const [reset, setReset] = useState(false);
  const active = useRef<HTMLDivElement>(null);
  const pending = useRef<AbortController | undefined>(undefined);

  function load() {
    if (!next || pending.current) return;
    const controller = new AbortController();
    pending.current = controller;
    const query = new URLSearchParams({page: String(next.page)});
    if (next.cursor) query.set('cursor', next.cursor);
    setBusy(true);
    setError('');
    const url = '/api/v1/works/' + [source, workId].map(encodeURIComponent).join('/') + '/related?' + query;
    void request<RelatedPage>(url, {signal: controller.signal}).then(result => {
      if (controller.signal.aborted) return;
      if (result.reset) setReset(true);
      setItems(previous => result.reset ? result.items : [...previous, ...result.items]);
      const more = result.hasNext && (!result.cursor || result.cursor !== next.cursor);
      setNext(more ? {page: (result.page ?? next.page) + 1, cursor: result.cursor} : null);
    }).catch(reason => {
      if (!controller.signal.aborted) setError(reason instanceof Error ? reason.message : t('请求未能完成。'));
    }).finally(() => {
      if (pending.current === controller) {
        pending.current = undefined;
        setBusy(false);
      }
    });
  }

  // The parent keys this panel by source, work and capability. Only the first page loads automatically.
  useEffect(() => {
    if (!remote || !active.current) return;
    const observer = new IntersectionObserver(entries => {
      if (!entries.some(entry => entry.isIntersecting)) return;
      observer.disconnect();
      load();
    }, {rootMargin: '300px'});
    observer.observe(active.current);
    return () => {
      observer.disconnect();
      pending.current?.abort();
      pending.current = undefined;
    };
  }, []);

  const combined = reset || !Array.isArray(initial) ? items : [...initial, ...items];
  return (
    <RelatedShelf source={source} title={t('相关作品')} items={combined} navigate={navigate}>
      {next && <div ref={active} className="action-row">
        {busy ? <span role="status">{t('正在读取相关作品')}</span> : <>
          {error && <span role="status">{error}</span>}
          <button className="chip" onClick={load}>
            {error ? t('重试相关作品') : t('继续读取相关作品')}
          </button>
        </>}
      </div>}
    </RelatedShelf>
  );
}
