import { useEffect, useLayoutEffect, useRef, type ReactNode } from 'react';
import { t } from '../i18n.js';

export function WorkHeading({ title, subtitle, children }: { title: string; subtitle?: string; children: ReactNode }) {
  const heading = useRef<HTMLHeadingElement>(null);
  const dialog = useRef<HTMLDialogElement>(null);
  const hold = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const origin = useRef({ x: 0, y: 0 });
  const cancel = () => clearTimeout(hold.current);
  useEffect(() => cancel, [title]);

  useLayoutEffect(() => {
    const text = heading.current!;
    const summary = text.closest<HTMLElement>('.work-heading')!;
    const column = summary.parentElement!;
    const cover = column.parentElement!.querySelector<HTMLElement>('.detail-cover')!;
    const measure = () => {
      const image = cover.getBoundingClientRect();
      const info = summary.getBoundingClientRect();
      const paired = image.width > 0 && (image.right <= info.left || info.right <= image.left);
      const block = getComputedStyle(column).display === 'contents' ? summary : column;
      const other = block.getBoundingClientRect().height - text.getBoundingClientRect().height;
      const line = parseFloat(getComputedStyle(text).lineHeight);
      const count = paired && line ? Math.floor((image.height - other) / line) : 3;
      text.style.webkitLineClamp = String(Math.max(1, Math.min(count, 6)));
    };
    const observer = new ResizeObserver(measure);
    for (const element of [cover, column, summary, text]) observer.observe(element);
    measure();
    return () => observer.disconnect();
  }, [title, subtitle]);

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
        <h1 ref={heading}>{title}</h1>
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
