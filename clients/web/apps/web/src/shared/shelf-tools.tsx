import { useCallback, useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { t } from '../i18n.js';

type Props = {
  title: string;
  value: string;
  onChange: (value: string) => void;
  total: number;
  countInHeader?: boolean;
  filtered: boolean;
  lookup: boolean;
  reveal?: boolean;
  compact?: boolean;
  children: ReactNode;
};

/** Collapsing the tools must not reset a filter, an import, or an editor in progress. */
export function ShelfTools({title, value, onChange, total, countInHeader, filtered, lookup, reveal, compact, children}: Props) {
  const [expanded, setExpanded] = useState(Boolean(reveal));
  useEffect(() => { if (reveal) setExpanded(true); }, [reveal]);
  const id = useId();
  return (
    <div className="shelf-tools" data-compact={compact || undefined}>
      {compact && <button type="button" className="shelf-manage" aria-expanded={expanded} aria-controls={id}
        onClick={() => setExpanded(!expanded)}>{t('管理')}</button>}
      {lookup && (
        <div className="shelf-lookup">
          <input type="search" aria-label={title} placeholder={title} value={value} onChange={e => onChange(e.target.value)} />
          {!countInHeader && <span className="chapter-state">{t('共 {value0} 项', {value0: total})}</span>}
          <button className={'chip shelf-tool-toggle' + (filtered ? ' active' : '')}
            aria-label={t('筛选与管理')} title={t('筛选与管理')} aria-expanded={expanded} aria-controls={id} onClick={() => setExpanded(!expanded)}>
            <svg width="20" height="20" aria-hidden="true" viewBox="0 0 20 20" stroke="currentColor" strokeWidth="1.7" fill="none">
              <path d="M2 6h3m4 0h9M2 14h9m4 0h3"/><circle cx="7" cy="6" r="2"/><circle cx="13" cy="14" r="2"/>
            </svg>
            <span>{t('筛选与管理')}</span>
          </button>
        </div>
      )}
      <div id={id} className="shelf-tool-panel" data-expanded={(!lookup && !compact) || expanded}>{children}</div>
    </div>
  );
}

export function SelectionExit({ busy, cancel }: { busy: boolean; cancel: () => void }) {
  return <button type="button" className="chip selection-exit" disabled={busy} onClick={cancel}
    aria-label={t('取消选择')} title={t('取消选择')}>
    <svg width="20" height="20" viewBox="0 0 24 24" stroke="currentColor" strokeWidth="2" aria-hidden="true">
      <path d="M5 5l14 14M5 19L19 5" />
    </svg>
    <span>{t('取消选择')}</span>
  </button>;
}

// Keep-alive shelves must not consume Escape behind another page or an open dialog.
export function useSelectionEscape(active: boolean, cancelSelection: () => void) {
  useEffect(() => {
    if (!active) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'Escape' || event.defaultPrevented || event.isComposing || document.querySelector('dialog[open]')) return;
      if (event.target instanceof HTMLElement && event.target.closest('textarea, select, input:not([type=checkbox]), [contenteditable=true]')) return;
      event.preventDefault();
      cancelSelection();
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [active, cancelSelection]);
}

export function useSelectionCancel(active: boolean, setSelected: (keys: string[]) => void) {
  const origin = useRef<HTMLInputElement | null>(null);
  const cancelSelection = useCallback(() => {
    setSelected([]);
    if (origin.current?.isConnected) {
      origin.current.focus({ preventScroll: true });
      origin.current.scrollIntoView({ block: 'nearest' });
    }
  }, [setSelected]);
  useSelectionEscape(active, cancelSelection);
  return { origin, cancelSelection };
}
