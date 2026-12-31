import { useContext, useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { AdaptiveSheet, showToast } from '@hentai-park/design-system';
import { workIdentityKey } from '@hentai-park/domain-model';
import { api, type ApiWork } from '../api.js';
import { CategoryCatalog, SourceNames, hrefFor, navigateClick } from '../app/app-context.js';
import { TabChangesContext } from './tab-changes.js';
import { CategoryEditor } from '../collection-controls.js';
import { t } from '../i18n.js';
import { NavigationIcon } from '../browse-ui.js';
import { useBackDismissable, useSharedState } from '../native.js';
import { errorMessage } from '../page-ui.js';
import { PreferenceSettingsContext } from '../preferences.js';

type SimilarFavorite = NonNullable<Awaited<ReturnType<typeof api.similarFavorite>>['match']>;

export function FavoriteButton({ work, navigate, className, disabled, onChanged, onBeforeOpenModal, portalTarget }: {
  onChanged?: () => void;
  work: Pick<ApiWork, 'source' | 'workId' | 'title'>; navigate: (to: string) => void; className: string; disabled?: boolean;
  onBeforeOpenModal?: () => void; portalTarget?: HTMLElement | null;
}) {
  const { source, workId, title } = work;
  const shared = useSharedState();
  const changes = useContext(TabChangesContext).favorites;
  const favorite = shared.collections[workIdentityKey({ source, id: workId })]?.favorite === true;
  const prefs = useContext(PreferenceSettingsContext);
  const categories = useContext(CategoryCatalog);
  const sourceNames = useContext(SourceNames);
  const [match, setMatch] = useState<SimilarFavorite>();
  const [choosing, setChoosing] = useState(false);
  const [busy, setBusy] = useState(false);
  const pending = useRef<AbortController | null>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  useEffect(() => () => pending.current?.abort(), []);
  useBackDismissable(Boolean(match) || choosing, () => {
    setMatch(undefined);
    setChoosing(false);
  });

  async function change(confirmed = false) {
    if (pending.current) return;
    const controller = new AbortController();
    pending.current = controller;
    setBusy(true);
    try {
      if (!favorite && !confirmed) {
        const result = await api.similarFavorite(source, workId, controller.signal);
        if (controller.signal.aborted || !changes.active) return;
        if (result.match) { onBeforeOpenModal?.(); setMatch(result.match); return; }
      }
      setMatch(undefined);
      if (!favorite && prefs.askCategoryOnFavorite && (categories.loading || categories.error || categories.items.length)) {
        onBeforeOpenModal?.();
        setChoosing(true);
        return;
      }
      const previousFavorite = favorite;
      const saved = await api.setLibrary({ source, workId, favorite: !previousFavorite });
      if (!changes.active) return;
      const key = workIdentityKey({ source, id: workId });
      const change = { key, source, workId, version: saved.version, favorite: !previousFavorite, title };
      changes.forget(key);
      onChanged?.();
      showToast(t(previousFavorite ? '已取消本地收藏' : '已在本地收藏') + ' · ' + title, 'success', {
        replaceKey: 'favorite:' + key,
        onExpire: () => changes.remember(change),
        actionLabel: t('撤销'),
        batch: {
          key: previousFavorite ? 'unfavorite' : 'favorite',
          message: count => t(previousFavorite ? '已取消收藏 {count} 项' : '已收藏 {count} 项', { count }),
          label: count => t('撤销这 {count} 项', { count }),
          failure: (count, reason, total) => total === 1 ? errorMessage(reason) : t('有 {count} 项未能撤销，请核对收藏。', { count }),
        },
        onAction: () => changes.undo(change),
      });
    } catch (reason) {
      if (changes.active && !controller.signal.aborted) showToast(errorMessage(reason), 'danger');
    } finally {
      pending.current = null;
      setBusy(false);
    }
  }

  const button = <button ref={trigger} type="button" className={className} aria-pressed={favorite} title={t(favorite ? '取消本地收藏' : '加入本地收藏')}
      disabled={disabled || busy || !shared.collectionsReady} onClick={() => void change()}>
      <span className="mobile-browse-only"><NavigationIcon name="favorite" /></span>
      <span className="browse-action-label">{t(favorite ? '取消本地收藏' : '加入本地收藏')}</span>
    </button>;
  return <>
    {portalTarget === undefined ? button : portalTarget && createPortal(button, portalTarget)}
    {match && <AdaptiveSheet open title={t('书库中已有相似作品')} onClose={() => setMatch(undefined)}>
      <p>{match.title}（{sourceNames[match.source] ?? match.source}）</p>
      <div className="action-row">
        <button className="chip" onClick={() => setMatch(undefined)}>{t('取消')}</button>
        <a className="secondary-link" href={hrefFor(match)} onClick={event => {
          navigateClick(event, navigate, hrefFor(match));
          if (event.defaultPrevented) setMatch(undefined);
        }}>{t('打开已有')}</a>
        <button className="primary-link" disabled={busy} onClick={() => void change(true)}>{t('仍然收藏')}</button>
      </div>
    </AdaptiveSheet>}
    {choosing && <CategoryEditor source={source} workId={workId} title={title} openRequest={1} favoriteOnSave
      onFinish={() => { setChoosing(false); trigger.current?.focus(); }} />}
  </>;
}
