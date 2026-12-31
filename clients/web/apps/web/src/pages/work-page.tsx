// 读取作品详情和章节。验证完成后按当前作品及失败阶段恢复读取，避免重复加载已成功的内容。
import { WorkHeading } from './work-heading.js';
import { selectAlbum } from '../voice-timeline.js';
import { useResultFilters } from '../result-filters.js';
import { DetailTags, DetailTagActions } from './detail-tag-actions.js';
import { useContext, useEffect, useRef, useState, type ReactNode } from 'react';
import { EmptyState, StatusMessage, showToast } from '@hentai-park/design-system';
import { workIdentityKey, type WorkTag } from '@hentai-park/domain-model';
import { api, type ApiChapter } from '../api.js';
import { SourceNames, navigateClick } from '../app/app-context.js';
import { NavigationIcon, mediaLabels, workCoverAspect } from '../browse-ui.js';
import { HistoryCardActions } from '../shared/history-card-actions.js';
import { TabChangesContext } from '../shared/tab-changes.js';
import { CategoryEditor, ChapterDownloads, selectableChapter, supportsChapterDownloads } from '../collection-controls.js';
import { WorkAuthors, WorkDetails, WorkEditions, WorkFacts } from '../content-controls.js';
import { CoverImage } from '../cover-image.js';
import { MetadataCodeSearch } from '../ranking-search.js';
import { GameResources, TavernSourcePanel } from '../extended-pages.js';
import { t } from '../i18n.js';
import { DiscoveryTitle, isRemoteSource } from '../discovery-translation.js';
import { TranslateText } from '../language-tools.js';
import { useBackDismissable } from '../native.js';
import { StateView, errorMessage, useAsync, useServerVersion } from '../page-ui.js';
import { FavoriteButton } from '../shared/favorite-button.js';
import { MediaDownloadButton } from '../shared/media-download-button.js';
import { TagPackReminder } from '../tag-pack-reminder.js';
import { useOpenedSubscription } from '../subscription-navigation.js';
import {
  // 章节续页受阻时保留已读目录，只恢复该页。
  ReadVerification,
  // 确认目录失败是否具备原地验证能力。
  verificationIdOf,
} from '../source-login-controls.js';

function WorkIdentityActions({ title, id, code, address }: {
  title: string; id: string; code: unknown; address?: string;
}) {
  const [error, setError] = useState(false);
  let url: string | undefined;
  try {
    const original = new URL(address ?? '');
    if (original.protocol === 'https:' && !original.username && !original.password) url = original.href;
  } catch { /* An absent or invalid original is not a shareable link. */ }
  const copy = async (value: string) => {
    setError(false);
    try { await navigator.clipboard.writeText(value); showToast(t('已复制'), 'success'); }
    catch { setError(true); }
  };
  const share = async () => {
    if (!url) return;
    setError(false);
    try { await navigator.share({ title, text: title, url }); }
    catch (e) { if (!(e instanceof DOMException && e.name === 'AbortError')) setError(true); }
  };
  const nativeShare = !!url && typeof navigator.share === 'function' &&
    (!navigator.canShare || navigator.canShare({ title, text: title, url }));
  return <div className="identity-actions">
    <button type="button" className="plain-tool" onClick={() => void copy(title)}>{t('复制标题')}</button>
    <button type="button" className="plain-tool" onClick={() => void copy(id)}>{t('复制作品编号')}</button>
    {typeof code === 'string' && code.trim() && code !== id &&
      <button type="button" className="plain-tool" onClick={() => void copy(code)}>{t('复制资料编号')}</button>}
    {url && <a className="secondary-link" href={url} target="_blank" rel="noopener noreferrer">{t('打开原站')}</a>}
    {url && (nativeShare
      ? <button type="button" className="plain-tool" onClick={() => void share()}>{t('分享链接')}</button>
      : <button type="button" className="plain-tool" onClick={() => void copy(title + '\n' + url)}>{t('复制标题与链接')}</button>)}
    {error && <p role="alert">{t('操作失败，请重试')}</p>}
  </div>;
}

export function WorkPage({
  parts,
  directory,
  requestedChapter,
  navigate,
  renderArticleReader,
}: {
  parts: string[];
  directory?: string;
  requestedChapter?: string;
  navigate: (to: string, replace?: boolean) => void;
  renderArticleReader: (parts: string[]) => ReactNode;
}) {
  const sourceNames = useContext(SourceNames);
  const source = decodeURIComponent(parts[0] ?? '');
  const id = decodeURIComponent(parts[1] ?? '');
  const { blocks } = useContext(TabChangesContext);
  const [blockRevision, refreshBlocks] = useState(0);
  const identity = workIdentityKey({ source, id });
  const [revealedWork, revealWork] = useState<string>();
  const temporarilyVisible = revealedWork === identity;
  useEffect(() => revealWork(undefined), [identity]);
  useEffect(() => blocks.onSaved(() => {
    revealWork(undefined);
    refreshBlocks(value => value + 1);
  }), [blocks]);
  const [readRetry, retryRead] = useState<{ error: unknown }>();
  const interrupted = useRef<{
    error: unknown;
    work: Awaited<ReturnType<typeof api.work>>;
    chapters?: Awaited<ReturnType<typeof api.chapters>>;
    cursors: Set<string>;
  } | undefined>(undefined);
  const state = useAsync(
    async (signal) => {
      // 首次定位章节可能读过多页。仅当前错误触发的重试可接续，换作品或重新进入都从详情开始。
      const saved = readRetry && interrupted.current?.error === readRetry.error ? interrupted.current : undefined;
      interrupted.current = undefined;
      const work = saved?.work ?? await api.work(source, id, signal);
      let chapters = saved?.chapters;
      const cursors = saved?.cursors ?? new Set<string>();
      try {
        if (!chapters && !work.capabilities.metadataOnly && !['game', 'tavern'].includes(work.mediaKind)) {
          chapters = await api.chapters(source, id, { directoryId: directory }, signal);
        }
        while (requestedChapter && chapters && !chapters.items.some(row => row.chapterId === requestedChapter)) {
          const next = chapters.page?.nextCursor;
          if (!next || cursors.has(next)) break;
          const page = await api.chapters(source, id, { directoryId: directory, cursor: next }, signal);
          cursors.add(next);
          chapters.items = chapters.items.concat(page.items);
          chapters.page = page.page;
        }
      } catch (error) {
        if (!signal.aborted && verificationIdOf(error)) interrupted.current = { error, work, chapters, cursors };
        throw error;
      }
      return [work, chapters] as const;
    },
    [source, id, directory, requestedChapter, blockRevision],
    undefined,
    { cacheKey: 'work:' + JSON.stringify([source, id, directory, requestedChapter]), refreshKey: readRetry },
  );
  const historyVersion = useServerVersion(undefined, true);
  const resume = useAsync(() => api.history({ source, workId: id, resume: true, limit: 1 }), [source, id, historyVersion]);
  const [extra, setExtra] = useState<ApiChapter[]>([]);
  const [cursor, setCursor] = useState<string | null>();
  const [moreError, setMoreError] = useState<unknown>();
  const [loadingMore, setLoadingMore] = useState(false);
  const pageRequest = useRef<AbortController | undefined>(undefined);
  const [activeTag, setActiveTag] = useState<WorkTag>();
  useBackDismissable(Boolean(activeTag), () => setActiveTag(undefined));

  useEffect(() => {
    setExtra([]);
    setCursor(state.data?.[1]?.page?.nextCursor);
    setMoreError(undefined);
    setLoadingMore(false);
    return () => {
      pageRequest.current?.abort();
      pageRequest.current = undefined;
    };
  }, [state.data]);

  const work = state.data?.[0];
  const chapters = [...(state.data?.[1]?.items ?? []), ...extra];
  const voiceFilter = useResultFilters(JSON.stringify([source, id]), Boolean(work?.voiceRoot), false, false, true);
  const visibleChapters = voiceFilter.directory(chapters, work?.voiceLanguageStatus);
  const requested = requestedChapter ? chapters.find(row => row.chapterId === requestedChapter) : undefined;
  const confirmed = Boolean(work && work.source === source && work.workId === id && !state.refreshing && !state.error && (!work.blocked || temporarilyVisible));
  const updateRead = useOpenedSubscription(confirmed && (!requestedChapter || Boolean(requested)));
  const kind = work?.mediaKind;
  const coverAspect = work && (work.capabilities.metadataOnly && !work.coverAspect ? 1.5 : workCoverAspect(work));
  const playback = kind === 'video' || kind === 'voice';
  const webVideoOnly = playback && work?.capabilities.webVideo === true && work.capabilities.videos !== true;
  const canRead = Boolean(
    chapters.length &&
      work?.capabilities.metadataOnly !== true &&
      (playback
        ? work?.capabilities.videos || work?.capabilities.webVideo
        : kind === 'article' || work?.capabilities.chapter || work?.capabilities.textChapter),
  );
  const canDownload = Boolean(work && !webVideoOnly && supportsChapterDownloads(work) &&
    visibleChapters.some(selectableChapter));
  const readable = (chapter: ApiChapter) =>
    chapter.nodeType ? ['audio', 'video', 'subtitle', 'image', 'script'].includes(chapter.nodeType) : canRead;
  const firstReadable = chapters.find(readable);
  const lastRead = resume.data?.items[0];
  const resumeChapter =
    lastRead?.chapterId &&
    work &&
    work.category !== 'live' &&
    !work.capabilities.metadataOnly &&
    !['game', 'tavern'].includes(work.mediaKind)
      ? { chapterId: lastRead.chapterId, nodeType: lastRead.nodeType ?? undefined }
      : undefined;
  const primaryChapter = resumeChapter ?? firstReadable;
  const chapterHref = (chapter: Pick<ApiChapter, 'chapterId' | 'nodeType'>) =>
    chapter.nodeType === 'directory'
      ? '/work/' + [source, id].map(encodeURIComponent).join('/') + '?directory=' + encodeURIComponent(chapter.chapterId)
      : (chapter.nodeType ? (['audio', 'video'].includes(chapter.nodeType) ? '/watch/' : '/read/') : playback ? '/watch/' : '/read/') +
        [source, id, chapter.chapterId].map(encodeURIComponent).join('/');
  const openChapter = (event: React.MouseEvent<HTMLAnchorElement>, chapter: Pick<ApiChapter,"chapterId"|"nodeType">) => {
    if (kind==='voice' && chapter.nodeType!=='directory' && !event.metaKey && !event.ctrlKey)
      selectAlbum(source,id,visibleChapters);
    navigateClick(event,navigate,chapterHref(chapter));
  };
  const requestedHref = confirmed && requested && readable(requested) ? chapterHref(requested) : undefined;
  useEffect(() => {
    if (requestedHref) navigate(requestedHref, true);
  }, [requestedHref, navigate]);

  const tags = work && <DetailTags key={workIdentityKey({source,id})} tags={work.tags ?? []}
    maxTerms={work.tagSearchMaxTerms} maxLength={work.tagSearchMaxLength} navigate={navigate} more={setActiveTag}
    authors={(Array.isArray(work.authors) && work.authors.length > 0) || work.authorSearch
      ? <WorkAuthors work={work} source={source} navigate={navigate} /> : null} />;
  const tagSheet = activeTag && <DetailTagActions key={JSON.stringify(activeTag)} tag={activeTag}
    subscribable={work?.capabilities.subscriptionUpdates === true} navigate={navigate} close={() => setActiveTag(undefined)} />;

  const more = async () => {
    if (!cursor || pageRequest.current) return;
    const request = pageRequest.current = new AbortController();
    setMoreError(undefined);
    setLoadingMore(true);
    try {
      const value = await api.chapters(source, id, { directoryId: directory, cursor }, request.signal);
      if (request.signal.aborted) return;
      setExtra((rows) => [...rows, ...value.items]);
      setCursor(value.page?.nextCursor);
    } catch (error) {
      if (!request.signal.aborted) setMoreError(error);
    } finally {
      if (pageRequest.current === request) {
        pageRequest.current = undefined;
        setLoadingMore(false);
      }
    }
  };
  const loadMore = cursor ? <div className="action-row">
    {moreError ? <>
      <span role="status">{errorMessage(moreError)}</span>
      <ReadVerification source={source} error={moreError} onRetry={() => void more()} />
    </> : null}
    <button className="chip" disabled={loadingMore} onClick={more}>
      {t(loadingMore ? '正在加载' : moreError ? '重试' : '加载更多章节')}
    </button>
  </div> : null;

  if (work && !temporarilyVisible && work.blocked) {
    return (
      <StatusMessage tone="warning" title={t('内容已被屏蔽')}>
        <button className="chip" onClick={() => revealWork(identity)}>
          {t('临时显示此作品')}
        </button>
      </StatusMessage>
    );
  }

  const previewNotice = work?.previewOnly && <p className="chapter-state">{t('仅原站公开预览')}</p>;
  const restore = work?.blocked && temporarilyVisible && (
    <button className="chip" onClick={() => revealWork(undefined)}>{t('恢复屏蔽')}</button>
  );
  const actions = work && <>
    <details key={identity} className="detail-secondary work-actions">
      <summary>{t('更多')}</summary>
      <WorkIdentityActions title={work.title} id={id} code={work.workCode} address={work.sourceUrl} />
      <HistoryCardActions work={work} detail onChanged={() => revealWork(undefined)} />
      {!work.capabilities.metadataOnly && <CategoryEditor source={source} workId={id} title={work.title} />}
      {work.tags?.length ? <TagPackReminder source={source} /> : null}
    </details>
    <WorkEditions work={work} source={source} workId={id} navigate={navigate} />
  </>;

  if (work?.mediaKind === 'article' && !work.capabilities.metadataOnly && firstReadable) {
    return (
      <>
        {previewNotice}
        <div className="action-row article-actions media-work-actions">
          <a
            className="secondary-link navigation-link"
            href={'/source/' + encodeURIComponent(source)}
            onClick={(event) => navigateClick(event, navigate, '/source/' + encodeURIComponent(source))}
          >
            {t('站点主页')}
          </a>
          <FavoriteButton key={workIdentityKey({ source, id })} work={work} className="chip" navigate={navigate} />
          {canDownload ? (
            <MediaDownloadButton
              source={source}
              workId={id}
              chapterId={firstReadable.chapterId}
              mediaKind="article"
              navigate={navigate}
            />
          ) : null}
        </div>
        {updateRead.error ? <button className="chip" onClick={updateRead.retry}>{t('标为已读')}</button> : null}
        {restore}
        {actions}
        {renderArticleReader([source, id, firstReadable.chapterId].map(encodeURIComponent))}
        {tagSheet}
        {tags}
        {chapters.length > 1 ? (
          <ul className="chapter-list">
            {chapters.map((chapter) => (
              <li key={chapter.chapterId}>
                <a href={chapterHref(chapter)} onClick={(event) => openChapter(event, chapter)}>
                  {!chapter.nodeType && chapter.title !== chapter.chapterId ? <DiscoveryTitle source={source} text={chapter.title} /> : chapter.title}
                </a>
              </li>
            ))}
          </ul>
        ) : null}
        {loadMore}
        <WorkDetails
          work={work}
          source={source}
          workId={id}
          navigate={navigate}
          readHref={kind === 'comic' && primaryChapter ? chapterHref(primaryChapter) : undefined}
        />
      </>
    );
  }

  if (state.loading && !work) {
    return (
      <>
        <a
          className="back-link"
          href={'/source/' + encodeURIComponent(source)}
          onClick={(event) => navigateClick(event, navigate, '/source/' + encodeURIComponent(source))}
        >
          {t('返回站点')}
        </a>
        <section className="detail-layout work-overview detail-skeleton" aria-busy="true" aria-label={t('正在加载')}>
          <div className="detail-cover skeleton-block" />
          <div className="work-overview-content">
            <div className="skeleton-heading">
              <div className="skeleton-line skeleton-line-title" />
              <div className="skeleton-line skeleton-line-meta" />
            </div>
            <div className="skeleton-actions">
              <span className="skeleton-button" />
              <span className="skeleton-button" />
              <span className="skeleton-button" />
            </div>
            <div className="skeleton-facts">
              <span />
              <span />
              <span />
            </div>
          </div>
        </section>
      </>
    );
  }

  return (
    <>
      <a
        className="back-link"
        href={'/source/' + encodeURIComponent(source)}
        onClick={(event) => navigateClick(event, navigate, '/source/' + encodeURIComponent(source))}
      >
        {t('返回站点')}
      </a>
      <StateView loading={false} error={state.error} empty={false}
        read={{ source, onRetry: () => retryRead({ error: state.error }) }}>
        {work ? (
          <>
            <section
              className={
                'detail-layout work-overview detail-' +
                work.mediaKind +
                (work.capabilities.metadataOnly ? ' detail-metadata detail-category-' + work.category : '') +
                (!work.coverAuthorization ? ' without-cover' : '') +
                (coverAspect && coverAspect > 1.15 ? ' wide-cover' : '')
              }
            >
              <div
                className={'detail-cover ' + (!work.coverAuthorization ? 'cover-empty' : '')}
                style={{ aspectRatio: coverAspect }}
              >
                {work.coverAuthorization ? (
                  <CoverImage
                    authorization={work.coverAuthorization}
                    alt={work.title + t('封面')}
                    className="cover-image"
                    retryLabel={t('重试封面')}
                    eager
                    allowUnblur
                    sourceBlurred={work.coverBlurred}
                  />
                ) : null}
                <span className="cover-kind">
                  {t(work.capabilities.metadataOnly ? '资料' : mediaLabels[kind ?? ''] ?? kind ?? '')}
                </span>
              </div>

              <div className="work-overview-content">
                <WorkHeading source={source} title={work.title} subtitle={typeof work.subtitle === 'string' ? work.subtitle : undefined}>
                  <p className="chapter-state" style={{ overflowWrap: 'anywhere' }}>
                    {t('来源：')}
                    <a
                      href={'/source/' + encodeURIComponent(work.source)}
                      onClick={(event) => navigateClick(event, navigate, '/source/' + encodeURIComponent(work.source))}
                    >
                      {sourceNames[work.source] ?? work.source}
                    </a>
                    {t(' · 编号：')}
                    {typeof work.workCode === 'string' && work.workCode ? work.workCode : work.workId}
                  </p>
                  <WorkFacts work={work} />
                </WorkHeading>
                {Array.isArray(work.actors) && work.actors.length ? (
                  <p>
                    {t('出演：')}
                    {work.actors.join(' · ')}
                  </p>
                ) : null}

                {previewNotice}
                <div className="action-row">
                  {work.capabilities.metadataOnly && typeof work.workCode === 'string' && work.workCode ? (
                    <MetadataCodeSearch category={work.category ?? ''} keyword={work.workCode} navigate={navigate} />
                  ) : null}
                  {primaryChapter ? (
                    <a
                      className="primary-link"
                      href={chapterHref(primaryChapter)}
                      onClick={(event) => openChapter(event, primaryChapter)}
                    >
                      {primaryChapter.nodeType && !['audio', 'video'].includes(primaryChapter.nodeType)
                        ? t('查看附件')
                        : resumeChapter
                          ? playback
                            ? t('继续播放')
                            : t('继续阅读')
                          : webVideoOnly
                            ? t('打开网页播放器')
                            : playback
                              ? t('开始播放')
                              : t('开始阅读')}
                    </a>
                  ) : null}
                  {canDownload ? (
                    <a className="secondary-link" href="#chapter-downloads">
                      <span className="mobile-browse-only"><NavigationIcon name="/downloads" /></span>
                      <span className="browse-action-label">{t('选择章节下载')}</span>
                    </a>
                  ) : null}
                  {!work.capabilities.metadataOnly ? (
                    <FavoriteButton key={workIdentityKey({ source, id })} work={work} className="secondary-link" navigate={navigate} />
                  ) : (
                    <span>{t('资料条目 · 仅供查询原站信息')}</span>
                  )}
                </div>

                {restore}
                {actions}
                {resumeChapter ? (
                  <p className="chapter-state">
                    {lastRead?.chapterTitle ?? resumeChapter.chapterId}
                    {lastRead?.page != null
                      ? ' · ' + t('第 {value0} 页', { value0: lastRead.page + 1 })
                      : lastRead?.position
                        ? ' · ' + Math.floor(lastRead.position) + t('秒')
                        : ''}
                  </p>
                ) : null}
                {updateRead.error ? <button className="chip" onClick={updateRead.retry}>{t('标为已读')}</button> : null}

                {work.capabilities.onlineGame || work.capabilities.gameResources ? (
                  <GameResources key={'game:' + workIdentityKey({ source, id })} source={source} workId={id} title={work.title} online={work.capabilities.onlineGame === true} />
                ) : null}
                {work.capabilities.tavernAsset ? <TavernSourcePanel source={source} workId={id} /> : null}
              </div>
            </section>

            <section className="detail-body">
              <WorkFacts work={work} expanded />
              {work.summary?.trim() && work.summary !== work.subtitle ? (
                <details className="detail-summary" open>
                  <summary>{t('简介')}</summary>
                  <p className="lead">{work.summary}</p>
                  {isRemoteSource(source) && <TranslateText text={work.summary} />}
                </details>
              ) : null}

              {tags}
            </section>

            {tagSheet}

            {!work.capabilities.metadataOnly &&
            !webVideoOnly &&
            work.category !== 'live' &&
            !['game', 'tavern'].includes(work.mediaKind) ? (
              <section className="section-block">
                {work.voiceRoot ? (
                  <nav className="action-row" aria-label={t('音声目录导航')}>
                    <a
                      href={'/work/' + [source, id].map(encodeURIComponent).join('/')}
                      onClick={(event) =>
                        navigateClick(event, navigate, '/work/' + [source, id].map(encodeURIComponent).join('/'))
                      }
                    >
                      {work.voiceRoot.name}
                    </a>
                    {directory ? <span>{t(' / 当前目录')}</span> : null}
                  </nav>
                ) : null}
                {voiceFilter.controls}
                {visibleChapters.length ? (
                  <ChapterDownloads
                    key={workIdentityKey({ source, id }) + ':' + (directory ?? '')}
                    source={source}
                    workId={id}
                    chapters={visibleChapters}
                    isVideo={kind === 'video'}
                    allowDownload={canDownload}
                    hasMore={Boolean(cursor)}
                    renderChapter={(chapter) =>
                      readable(chapter) || chapter.nodeType === 'directory' ? (
                        <a
                          href={chapterHref(chapter)}
                          onClick={(event) => openChapter(event, chapter)}
                        >
                          <span>{!chapter.nodeType && chapter.title !== chapter.chapterId ? <DiscoveryTitle source={source} text={chapter.title} /> : chapter.title}</span>
                          <span className="chapter-state">
                            {t(
                              (
                                {
                                  directory: '目录',
                                  audio: '音频',
                                  video: '视频',
                                  subtitle: '字幕',
                                  image: '图片',
                                  script: '文本',
                                  other: '文件',
                                  unread: '未读',
                                  reading: '阅读中',
                                  read: '已读',
                                  completed: '已读',
                                } as Record<string, string>
                              )[chapter.nodeType ?? chapter.readState] ?? '',
                            )}
                          </span>
                        </a>
                      ) : (
                        <span>
                          {!chapter.nodeType && chapter.title !== chapter.chapterId ? <DiscoveryTitle source={source} text={chapter.title} /> : chapter.title}
                          <small className="chapter-state">{t('当前来源能力不支持站内阅读或播放')}</small>
                        </span>
                      )
                    }
                  />
                ) : (
                  <EmptyState title={t('暂无章节')} detail={t('服务端没有返回可阅读章节。')} />
                )}
                {loadMore}
              </section>
            ) : null}

            <WorkDetails
              work={work}
              source={source}
              workId={id}
              navigate={navigate}
              readHref={kind === 'comic' && primaryChapter ? chapterHref(primaryChapter) : undefined}
            />
          </>
        ) : null}
      </StateView>
    </>
  );
}
