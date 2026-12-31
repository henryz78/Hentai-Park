import { useEffect, useReducer } from 'react';
import { focusBrowseAnchor } from '../native.js';

export function defaultLayout(manifest?: Record<string, unknown>, items?: readonly {mediaKind?: string | null}[]): 'list' | 'grid' {
  if (items?.length && items.every(item => item.mediaKind === 'novel')) return 'list';
  if (manifest?.browseLayout === 'grid' || manifest?.browseLayout === 'list') return manifest.browseLayout;
  return manifest?.type === 'novel' || manifest?.category === 'novel' ? 'list' : 'grid';
}

// A layout switch changes only this history entry. Request, cursor, focus and return state share one identity.
export function useBrowseView() {
  const [, redraw] = useReducer(n => n + 1, 0);
  const current = new URLSearchParams(location.search).get('view');
  const change = (next?: 'grid' | 'list' | 'grouped') => {
    const url = new URL(location.href);
    if (next) url.searchParams.set('view', next);
    else url.searchParams.delete('view');
    const anchor = cards().find(card => card.getBoundingClientRect().bottom > 0 && card.getBoundingClientRect().top < innerHeight);
    const top = anchor?.getBoundingClientRect().top;
    history.replaceState(history.state, '', url);
    redraw();
    if (anchor && top !== undefined) requestAnimationFrame(() => {
      if (location.href !== url.href) return;
      const target = cards().find(card => card.dataset.siteCard === anchor.dataset.siteCard);
      if (target) window.scrollBy(0, target.getBoundingClientRect().top - top);
    });
  };
  return { current, change };
}

const cards = () => Array.from(document.querySelectorAll<HTMLElement>('[data-site-card]'))
  .filter(card => card.getClientRects().length);
const returns = new Map<number, { id: string; index: number; top: number }>();
let serial = 0;
for (const event of ['hp:session-rotated', 'hp:unauthorized', 'hp:app-locked', 'hp:browse-invalidated']) {
  window.addEventListener(event, () => returns.clear());
}

export function useCardReturn(ready: boolean) {
  const route = location.pathname + location.search;
  useEffect(() => {
    function remember(event: MouseEvent) {
      if (!(event.target instanceof Element) || event.button || event.altKey || event.metaKey || event.ctrlKey || event.shiftKey) return;
      const card = event.target.closest('a')?.closest<HTMLElement>('[data-site-card]');
      if (!card?.dataset.siteCard) return;
      returns.set(++serial, { id: card.dataset.siteCard, index: cards().indexOf(card), top: card.getBoundingClientRect().top });
      if (returns.size > 32) returns.delete(returns.keys().next().value!);
      history.replaceState({ ...history.state, hpCardReturn: serial }, '');
    }
    document.addEventListener('click', remember, true);
    return () => document.removeEventListener('click', remember, true);
  }, []);
  useEffect(() => {
    if (!ready || location.hash) return;
    const token = history.state?.hpCardReturn;
    const anchor = returns.get(token);
    if (!anchor) return;
    let frame = requestAnimationFrame(() => {
      frame = requestAnimationFrame(() => {
        if (history.state?.hpCardReturn !== token) return;
        const visible = cards();
        const item = visible.find(card => card.dataset.siteCard === anchor.id) ?? visible[Math.min(anchor.index, visible.length - 1)];
        if (!item) return;
        returns.delete(token);
        const link = item.querySelector('a');
        if (link) focusBrowseAnchor(link);
        window.scrollBy(0, item.getBoundingClientRect().top - anchor.top);
      });
    });
    return () => cancelAnimationFrame(frame);
  }, [ready, route]);
}
