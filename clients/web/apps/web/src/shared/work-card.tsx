import { memo, useContext, useMemo, useRef, useState, type CSSProperties } from 'react';
import { AdaptiveSheet } from '@hentai-park/design-system';
import { workIdentityKey } from '@hentai-park/domain-model';
import { useProgress } from '../progress-index.js';
import type { ApiWork } from '../api.js';
import { CategoryCatalog, SourceNames, hrefFor, navigateClick } from '../app/app-context.js';
import { NavigationIcon, MediaPlaceholderIcon, computeBatchAspect, mediaLabels, workCoverAspect } from '../browse-ui.js';
import { FavoriteButton } from './favorite-button.js';
import { CategoryEditor, selectableChapter, supportsChapterDownloads } from '../collection-controls.js';
import { CoverImage } from '../cover-image.js';
import { t } from '../i18n.js';
import { TranslatedTag } from '../language-tools.js';
import { useBackDismissable, useSharedSelector } from '../native.js';
import { PreferenceSettingsContext } from '../preferences.js';
import { BookJacket, workAuthors } from './book-jacket.js';
import { DiscoveryTitle, isRemoteSource } from '../discovery-translation.js';
import { HistoryCardActions } from './history-card-actions.js';

function formatCompactMeta(work: ApiWork): string {
  const parts: string[] = [];
  if (typeof work.pages === 'number' && work.pages > 0) parts.push(`${work.pages}P`);
  if (work.duration !== undefined && String(work.duration).trim()) parts.push(String(work.duration));
  if (work.rating !== undefined && work.rating !== null) parts.push(`★ ${work.rating}`);
  if (work.badge) parts.push(work.badge);
  return parts.slice(0, 2).join(' · ');
}

export const WorkCard = memo(function WorkCard({
  work,
  navigate,
  manageCollections = false,
  cacheScope = 'transient',
  selection,
  openHref,
  compact = false,
  progressLabel,
  progressRatio,
  coverAspect,
  layout = 'grid',
  onRemove,
  heading: Heading = 'h3',
}: {
  heading?: 'h2' | 'h3';
  work: ApiWork;
  navigate: (to: string) => void;
  manageCollections?: boolean;
  cacheScope?: 'cards' | 'transient';
  selection?: { selected: boolean; toggle: () => void; disabled?: boolean };
  openHref?: string;
  compact?: boolean;
  progressLabel?: string;
  progressRatio?: number;
  coverAspect?: number;
  layout?: 'grid' | 'list';
  onRemove?: (trigger: HTMLButtonElement | null) => void;
}) {
  const prefs = useContext(PreferenceSettingsContext);
  const href = hrefFor(work);
  const categoryNames = useContext(CategoryCatalog).names;
  const sourceNames = useContext(SourceNames);
  const identity = workIdentityKey({ source: work.source, id: work.workId });
  const isLive = work.category === 'live';
  // Articles download inline. Voice folders require choosing a playable child in the directory first.
  const hasDownloadTarget = work.mediaKind !== 'article' && work.presentation !== 'post' &&
    (work.mediaKind !== 'voice' || (work.voiceRoot && selectableChapter({ nodeType: work.voiceRoot.type })));
  const collection = useSharedSelector((s) => s.collections[identity]);
  const incognito = useSharedSelector((s) => s.incognito);
  const progressState = useProgress(!isLive && incognito !== true ? identity : undefined);
  const categories = collection?.categoryIds ?? [];
  const [sheetOpen, setSheetOpen] = useState(false);
  const [favoriteSlot, setFavoriteSlot] = useState<HTMLSpanElement | null>(null);
  const [categoryOpenRequest, setCategoryOpenRequest] = useState(0);
  const menuButton = useRef<HTMLButtonElement>(null);
  const closeMenu = () => {
    setSheetOpen(false);
    requestAnimationFrame(() => menuButton.current?.focus({ preventScroll: true }));
  };
  useBackDismissable(sheetOpen, closeMenu);

  const frameAspect = layout === 'list' ? workCoverAspect(work) : coverAspect ?? workCoverAspect(work);
  const actionHref = openHref ?? href;
  const remote = isRemoteSource(work.source);
  const blur = useSharedSelector((state) => state.coverBlur);
  const book = layout === 'grid' && work.mediaKind === 'novel' && !work.coverAuthorization && !work.coverBlurred && !blur;
  const audio = layout === 'grid' && work.mediaKind === 'voice' && !work.coverAuthorization;
  const authorText = workAuthors(work);
  const extended = work.mediaKind === 'game' || work.mediaKind === 'voice' || work.mediaKind === 'novel';
  const sourceLabel = prefs.badgeSource !== false ? sourceNames[work.source] ?? work.source : '';
  const subtitleLine = [
    sourceLabel,
    authorText || work.subtitle || work.workCode || '',
  ]
    .filter(Boolean)
    .join(' · ');
  const scrimMeta = progressLabel ?? formatCompactMeta(work);

  const isFavorite = collection?.favorite === true && prefs.showFavoriteBadge !== false && !isLive;
  const hasUnread = !isLive && prefs.badgeUnread !== false && Number(work.unreadCount) > 0;
  const hasDownloaded = !isLive && prefs.badgeDownloaded !== false && work.downloaded === true;
  const hasTopBadges = isLive || isFavorite || hasUnread || hasDownloaded;

  const computedProgress = (() => {
    if (isLive || incognito === true) return undefined;
    if (typeof progressRatio === 'number' && Number.isFinite(progressRatio)) return Math.max(0, Math.min(1, progressRatio));
    if (!progressState) return undefined;
    if (typeof progressState.page === 'number' && typeof progressState.pageCount === 'number' && progressState.pageCount > 0) {
      return Math.max(0, Math.min(1, (progressState.page + 1) / progressState.pageCount));
    }
    if (typeof progressState.position === 'number' && typeof progressState.duration === 'number' && progressState.duration > 0) {
      return Math.max(0, Math.min(1, progressState.position / progressState.duration));
    }
    return undefined;
  })();

  return (
    <article
      data-site-card={JSON.stringify([work.source, work.workId])}
      className={
        'work-card browse-cover-card media-' +
        work.mediaKind +
        (compact ? ' compact-work-card' : '') +
        (book ? ' with-jacket' : '') +
        (audio ? ' audio-summary' : '') +
        (!work.coverAuthorization ? ' without-cover' : '')
      }
    >
      {selection ? (
        <label className="work-select">
          <input type="checkbox" checked={selection.selected} disabled={selection.disabled} onChange={selection.toggle} />
          <span className="sr-only">
            {t('选择作品')} {work.title}
          </span>
        </label>
      ) : null}

      <div
        style={book ? undefined : { aspectRatio: String(Number(frameAspect.toFixed(4))) }}
        className={
          'browse-cover-frame cover ' +
          (!work.coverAuthorization ? 'cover-empty' : '') +
          (work.coverBlurred ? ' source-blurred' : '')
        }
      >
        {work.coverAuthorization ? (
          <CoverImage
            authorization={work.coverAuthorization}
            alt={work.title + t('封面')}
            className="cover-image"
            retryLabel={t('重试封面')}
            scope={cacheScope}
            allowUnblur
            sourceBlurred={work.coverBlurred}
          />
        ) : book ? (
          <BookJacket work={work} />
        ) : (
          <MediaPlaceholderIcon mediaKind={work.mediaKind} category={work.category} />
        )}
        <a
          href={actionHref}
          className="browse-cover-link"
          tabIndex={0}
          aria-label={t('打开作品 ') + work.title + (progressLabel ? ' · ' + progressLabel : '')}
          title={book ? work.title : undefined}
          onClick={(event) => navigateClick(event, navigate, actionHref)}
        >
          {hasTopBadges ? (
            <div className="browse-cover-top-badges">
              {isLive ? <span className="browse-badge browse-badge-live">LIVE</span> : null}
              {isFavorite ? (
                <span className="browse-badge browse-badge-fav" aria-label={t('已在本地收藏')} title={t('已在本地收藏')}>
                  ★
                </span>
              ) : null}
              {hasUnread ? (
                <span className="browse-badge browse-badge-accent">
                  {work.unreadCount} {t('未读')}
                </span>
              ) : null}
              {hasDownloaded && !hasUnread ? <span className="browse-badge">{t('已下载')}</span> : null}
            </div>
          ) : null}
          {!isLive && !book ? (
            <div className="browse-cover-bottom-scrim" data-resume={progressLabel ? true : undefined}>
              <span>{t(work.capabilities.metadataOnly ? '资料' : mediaLabels[work.mediaKind] ?? work.mediaKind)}</span>
              {scrimMeta ? <span>{scrimMeta}</span> : null}
            </div>
          ) : null}
        </a>
        {computedProgress !== undefined && computedProgress > 0 ? (
          <div className="browse-card-progress" aria-hidden="true">
            <span style={{ width: `${Math.round(computedProgress * 100)}%` }} />
          </div>
        ) : null}
        <button
          ref={menuButton}
          type="button"
          className="browse-card-menu-btn"
          aria-haspopup="dialog"
          aria-label={t('更多操作') + ' · ' + work.title}
          onClick={(e) => {
            e.preventDefault();
            e.stopPropagation();
            setSheetOpen(true);
          }}
        >
          ⋯
        </button>
      </div>

      <div className="browse-card-body work-meta">
        {!book && (
          <Heading className="browse-card-title">
            <a title={work.title} href={actionHref} onClick={(event) => navigateClick(event, navigate, actionHref)}>
              <span>{remote ? <DiscoveryTitle text={work.title} /> : work.title}</span>
            </a>
          </Heading>
        )}
        {!book && subtitleLine ? (
          <p className="browse-card-subtitle">
            {extended && authorText ? (
              <>
                <span className="work-author" title={authorText}>{authorText}</span>
                {sourceLabel && <span className="card-source"> · {sourceLabel}</span>}
              </>
            ) : (
              <>
                <span className="desktop-card-meta">{subtitleLine}</span>
                {layout === 'grid' && work.subtitle ? <span className="mobile-browse-only">{work.subtitle}</span> : null}
              </>
            )}
          </p>
        ) : null}
        {audio && scrimMeta ? <span className="audio-info">{scrimMeta}</span> : null}
        {book && sourceLabel ? <p className="card-source browse-card-subtitle">{sourceLabel}</p> : null}
        {book && scrimMeta ? <p className="browse-card-subtitle">{scrimMeta}</p> : null}
        {work.summary?.trim() ? <p className="work-excerpt">{remote ? <DiscoveryTitle text={work.summary} /> : work.summary}</p> : null}
        {categories.length ? (
          <div className="collection-tags" role="group" aria-label={t('分类')}>
            {categories.map((category) => (
              <span className="collection-tag" key={category}>
                {categoryNames[category] ?? t('已归类')}
              </span>
            ))}
          </div>
        ) : null}
        {manageCollections ? <CategoryEditor source={work.source} workId={work.workId} title={work.title} /> : null}
      </div>

      {sheetOpen ? (
        <AdaptiveSheet open={sheetOpen} title={work.title} closeLabel={t('关闭')} onClose={closeMenu}>
          <div className="work-menu">
            <p className="muted">
              {sourceNames[work.source] ?? work.source}
              {work.workCode ? ' · ' + work.workCode : ''}
            </p>
            {work.tags?.length ? (
              <div className="work-menu-tags">
                {work.tags.slice(0, 12).map((tag, index) => (
                  <span key={index}>
                    <TranslatedTag source={tag.source} label={tag.label} namespace={tag.namespace} />
                  </span>
                ))}
              </div>
            ) : null}
            <div className="work-menu-main">
              <a
                className="primary-link"
                href={href}
                onClick={(event) => {
                  setSheetOpen(false);
                  navigateClick(event, navigate, href);
                }}
              >
                {t('打开作品')}
              </a>
              {!work.capabilities.metadataOnly ? <span className="favorite-button-slot" ref={setFavoriteSlot} /> : null}
            </div>
            <div className="work-menu-links">
              {!compact && hasDownloadTarget && supportsChapterDownloads(work) ? (
                <a
                  className="chip"
                  href={href + '#chapter-downloads'}
                  onClick={(event) => {
                    setSheetOpen(false);
                    navigateClick(event, navigate, href + '#chapter-downloads');
                  }}
                >
                  <NavigationIcon name="/downloads" />{t('选择章节下载')}
                </a>
              ) : null}
              {work.sourceUrl ? (
                <a className="chip" href={work.sourceUrl} target="_blank" rel="noopener noreferrer">
                  <NavigationIcon name="/sites" />{t('打开原站')}
                </a>
              ) : null}
              {onRemove ? (
                <button
                  type="button"
                  className="chip danger-action"
                  onClick={() => {
                    setSheetOpen(false);
                    onRemove(menuButton.current);
                  }}
                >
                  {t('从历史记录移除')}
                </button>
              ) : null}
            </div>
            {!work.capabilities.metadataOnly && (!compact || collection?.favorite) ? (
              <div className="collection-editor">
                <button type="button" className="chip" onClick={() => {
                  setSheetOpen(false);
                  setCategoryOpenRequest((value) => value + 1);
                }}>{t('编辑收藏分类')}</button>
              </div>
            ) : null}
            <HistoryCardActions work={work} onChanged={closeMenu} />
          </div>
        </AdaptiveSheet>
      ) : null}
      {!work.capabilities.metadataOnly ? (
        <FavoriteButton
          key={identity}
          work={work}
          className="secondary-link"
          navigate={navigate}
          onChanged={closeMenu}
          portalTarget={favoriteSlot}
          onBeforeOpenModal={() => setSheetOpen(false)}
        />
      ) : null}
      {categoryOpenRequest > 0 ? (
        <CategoryEditor
          source={work.source}
          workId={work.workId}
          title={work.title}
          openRequest={categoryOpenRequest}
          onFinish={() => {
            setCategoryOpenRequest(0);
            requestAnimationFrame(() => menuButton.current?.focus({ preventScroll: true }));
          }}
        />
      ) : null}
    </article>
  );
});

export function WorkGrid({
  firstAspect,
  items,
  view,
  navigate,
  manageCollections = false,
  cacheScope = 'transient',
  selection,
  editorial = false,
  openHref,
  heading,
}: {
  heading?: 'h2' | 'h3';
  firstAspect?: number;
  items: ApiWork[];
  openHref?: (work: ApiWork) => string | undefined;
  view: 'grid' | 'list';
  navigate: (to: string) => void;
  manageCollections?: boolean;
  cacheScope?: 'cards' | 'transient';
  selection?: { keys: string[]; toggle: (key: string) => void; disabled?: boolean; showBlocked?: boolean; setShowBlocked?: (show: boolean) => void };
  editorial?: boolean;
}) {
  const settings = useContext(PreferenceSettingsContext);
  const [reveal, setReveal] = useState(false);
  const showBlocked = selection?.showBlocked ?? reveal;
  const visible = useMemo(() => (showBlocked ? items : items.filter((work) => !work.blocked)), [items, showBlocked]);
  const selectedSet = useMemo(() => (selection ? new Set(selection.keys) : undefined), [selection?.keys]);
  const hasBlocked = useMemo(() => items.some((work) => work.blocked), [items]);
  const batchAspect = useMemo(() => firstAspect ?? computeBatchAspect(visible), [firstAspect, visible]);
  const isLandscape = view !== 'list' && batchAspect > 1.15;
  const userCols = view !== 'list' && Number(settings.gridColumns) > 0 ? Math.min(8, Math.max(1, Math.round(Number(settings.gridColumns)))) : 0;
  return (
    <>
      {hasBlocked ? (
        <button className="chip" aria-pressed={showBlocked} onClick={() => (selection?.setShowBlocked ?? setReveal)(!showBlocked)}>
          {showBlocked ? t('应用屏蔽规则') : t('临时显示原始结果')}
        </button>
      ) : null}
      <div
        className={
          'work-grid' +
          (view === 'list' ? ' list-view' : '') +
          (isLandscape ? ' grid-landscape' : '') +
          (view === 'list' && editorial ? ' editorial-list' : '')
        }
        data-user-cols={userCols > 0 ? 'true' : undefined}
        style={
          userCols > 0
            ? ({
                '--user-grid-cols': String(userCols),
                '--mobile-grid-cols': String(Math.min(userCols, 2)),
              } as CSSProperties)
            : undefined
        }
      >
        {visible.length === 0 && items.length > 0 ? <p role="status">{t('结果已被屏蔽规则过滤。')}</p> : null}
        {visible.map((work) => {
          const key = workIdentityKey({ source: work.source, id: work.workId });
          return (
            <WorkCard
              key={key}
              work={work}
              openHref={openHref?.(work)}
              navigate={navigate}
              heading={heading}
              manageCollections={manageCollections}
              cacheScope={cacheScope}
              coverAspect={batchAspect}
              layout={view}
              selection={
                selection
                  ? {
                      selected: selectedSet!.has(key),
                      disabled: selection.disabled,
                      toggle: () => selection.toggle(key),
                    }
                  : undefined
              }
            />
          );
        })}
      </div>
    </>
  );
}
