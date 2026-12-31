import { useEffect, useRef, useState, type ReactNode } from 'react';
import { AdaptiveSheet, showToast } from '@hentai-park/design-system';
import { DiscoveryTitle } from '../discovery-translation.js';
import { t } from '../i18n.js';
import { useBackDismissable } from '../native.js';

export function WorkHeading({ source, title, subtitle, children }: { source: string; title: string; subtitle?: string; children: ReactNode }) {
  const [open, setOpen] = useState(false);
  const hold = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const origin = useRef({ x: 0, y: 0 });
  const cancel = () => clearTimeout(hold.current);
  useEffect(() => cancel, [title]);
  useBackDismissable(open, () => setOpen(false));

  const full = subtitle && subtitle !== title ? title + '\n' + subtitle : title;
  const canCopy = typeof navigator !== 'undefined' && !!navigator.clipboard;
  const copyTitle = async () => {
    if (!canCopy) return;
    try {
      await navigator.clipboard.writeText(full);
      showToast(t('已复制'), 'success');
      setOpen(false);
    } catch {
      showToast(t('复制失败，请重试'), 'danger');
    }
  };
  return (
    <div className="work-heading">
      <div className="work-title" title={full}
        onPointerDown={event => {
          if (event.pointerType === 'mouse' || !event.isPrimary) return;
          cancel();
          origin.current = { x: event.clientX, y: event.clientY };
          hold.current = setTimeout(() => setOpen(true), 500);
        }}
        onPointerMove={event => {
          if (Math.hypot(event.clientX - origin.current.x, event.clientY - origin.current.y) > 10) cancel();
        }}
        onPointerCancel={cancel} onPointerUp={cancel} onPointerLeave={cancel}>
        <h1>
          <button type="button" className="work-title-button" aria-haspopup="dialog" onClick={() => setOpen(true)}>
            <span className="work-title-text"><DiscoveryTitle source={source} text={title} /></span>
          </button>
        </h1>
        {subtitle && subtitle !== title && <p className="chapter-state">{subtitle}</p>}
      </div>
      {children}
      <AdaptiveSheet
        open={open}
        title={t('标题')}
        closeLabel={t('关闭')}
        onClose={() => setOpen(false)}
        footer={canCopy ? <button type="button" className="primary-link" onClick={() => void copyTitle()}>{t('复制')}</button> : undefined}
      >
        <p className="work-title-full-copy">{full}</p>
      </AdaptiveSheet>
    </div>
  );
}
