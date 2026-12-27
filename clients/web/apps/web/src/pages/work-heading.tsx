import { useEffect, useRef, type ReactNode } from 'react';
import { DiscoveryTitle } from '../discovery-translation.js';
import { t } from '../i18n.js';

export function WorkHeading({ source, title, subtitle, children }: { source: string; title: string; subtitle?: string; children: ReactNode }) {
  const dialog = useRef<HTMLDialogElement>(null);
  const hold = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const origin = useRef({ x: 0, y: 0 });
  const cancel = () => clearTimeout(hold.current);
  useEffect(() => cancel, [title]);

  const full = subtitle && subtitle !== title ? title + '\n' + subtitle : title;
  return (
    <div className="work-heading">
      <div className="work-title" title={full} tabIndex={0} aria-haspopup="dialog"
        onKeyDown={event => {
          if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); dialog.current?.showModal(); }
        }}
        onPointerDown={event => {
          if (event.pointerType === 'mouse' || !event.isPrimary) return;
          cancel();
          origin.current = { x: event.clientX, y: event.clientY };
          hold.current = setTimeout(() => dialog.current?.showModal(), 500);
        }}
        onPointerMove={event => {
          if (Math.hypot(event.clientX - origin.current.x, event.clientY - origin.current.y) > 10) cancel();
        }}
        onPointerCancel={cancel} onPointerUp={cancel} onPointerLeave={cancel}>
        <h1><DiscoveryTitle source={source} text={title} /></h1>
        {subtitle && subtitle !== title && <p className="chapter-state">{subtitle}</p>}
      </div>
      {children}
      <dialog ref={dialog} className="work-title-dialog" aria-label={title}>
        <p>{full}</p>
        <form method="dialog"><button className="chip">{t('关闭')}</button></form>
      </dialog>
    </div>
  );
}
