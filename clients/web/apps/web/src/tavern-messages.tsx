import { useLayoutEffect, useRef, useState, type ReactNode, type RefObject } from 'react';
import { t } from './i18n.js';

type Props<T> = {
  rows: readonly T[];
  followTail: RefObject<boolean>;
  editing: boolean;
  children: (message: T, index: number) => ReactNode;
};

const windowSize = 64;
const stride = windowSize / 2;

/** Keep original message indices for editing and branching. Shift only half the window so
 * the first visible message can keep its screen position across a history fetch. */
export function TavernMessages<T>({rows, followTail, editing, children}: Props<T>) {
  const list = useRef<HTMLOListElement>(null);
  const [offset, setOffset] = useState<number | null>(null);
  const anchor = useRef<{node: HTMLElement; top: number} | undefined>(undefined);
  const tail = Math.max(0, rows.length - windowSize);
  const first = offset === null || followTail.current ? tail : Math.min(offset, tail);
  const last = Math.min(first + windowSize, rows.length);
  const shift = (step: number, explicit = false) => {
    const el = list.current;
    if (!el || editing || anchor.current) return;
    const next = Math.max(0, Math.min(first + step * stride, tail));
    if (next === first) return;
    const index = step < 0 ? first : last - 1;
    const item = el.querySelector<HTMLElement>('[data-message-index="' + index + '"]');
    if (!item) return;
    const focused = document.activeElement;
    if (!explicit && focused instanceof Element && el.contains(focused)) {
      const row = focused.closest<HTMLElement>('[data-message-index]');
      const selected = Number(row?.dataset.messageIndex);
      if (row && (selected < next || selected >= next + windowSize)) return;
    }
    if (explicit) el.focus({preventScroll: true});
    anchor.current = {node: item, top: item.getBoundingClientRect().top};
    followTail.current = false;
    setOffset(next === tail ? null : next);
  };

  useLayoutEffect(() => {
    const el = list.current;
    if (!el) return;
    const previous = anchor.current;
    anchor.current = undefined;
    if (previous && previous.node.isConnected) {
      el.scrollTop += previous.node.getBoundingClientRect().top - previous.top;
    } else if (followTail.current) {
      el.scrollTop = el.scrollHeight;
      if (offset !== null) setOffset(null);
    }
  }, [rows, first, offset, followTail]);

  return (
    <ol ref={list} className="tavern-messages" aria-live="polite" tabIndex={0} onScroll={event => {
      const el = event.currentTarget;
      const remaining = el.scrollHeight - el.clientHeight - el.scrollTop;
      followTail.current = last === rows.length && remaining < 64;
      if (first > 0 && el.scrollTop < 100) shift(-1);
      else if (last < rows.length && remaining < 100) shift(1);
    }}>
      {first > 0 && <li role="presentation">
        <button type="button" className="chip" disabled={editing} onClick={() => shift(-1, true)}>{t('查看更早消息')}</button>
      </li>}
      {rows.slice(first, last).map((message, index) => children(message, first + index))}
      {last < rows.length && <li role="presentation">
        <button type="button" className="chip" disabled={editing} onClick={() => shift(1, true)}>{t('查看较新消息')}</button>
      </li>}
    </ol>
  );
}
