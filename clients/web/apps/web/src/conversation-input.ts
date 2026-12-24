import { useLayoutEffect, useMemo, useRef, useState } from 'react';
import { sharedStateStore, useSharedState } from './native.js';

const keyFor = (asset: string, conversation?: string) =>
  'hp-tavern-input-v2:' + JSON.stringify([asset, conversation ?? null]);

function read(key: string) {
  try { return localStorage.getItem(key) ?? ''; } catch { return ''; }
}

/** An unbound composer has its own slot. Never flush a draft under a replacement identity. */
export function useConversationInput(asset: string, conversation?: string) {
  const { incognito } = useSharedState();
  const key = keyFor(asset, conversation);
  const ticket = useMemo(() => ({
    key, incognito, initial: incognito === false ? read(key) : '',
  }), [key, incognito]);
  const current = useRef<typeof ticket | null>(null);
  const [edit, setEdit] = useState<{ticket: typeof ticket; text: string; failed: boolean}>();
  const latest = useRef('');
  const pending = useRef<string | undefined>(undefined);
  const timer = useRef<number | undefined>(undefined);
  const value = edit?.ticket === ticket ? edit.text : ticket.initial;
  const live = () => current.current === ticket && sharedStateStore.getSnapshot().incognito === incognito;

  const flush = (notify = true) => {
    if (current.current !== ticket) return false;
    window.clearTimeout(timer.current);
    const text = pending.current;
    if (text === undefined || ticket.incognito !== false) return true;
    try {
      if (text) localStorage.setItem(ticket.key, text);
      else localStorage.removeItem(ticket.key);
      pending.current = undefined;
      if (notify) setEdit(old => old?.ticket === ticket && old.failed ? {...old, failed: false} : old);
      return true;
    } catch {
      if (notify) setEdit({ticket, text, failed: true});
      return false;
    }
  };

  useLayoutEffect(() => {
    current.current = ticket;
    latest.current = ticket.initial;
    const save = () => { flush(); };
    const hidden = () => { if (document.hidden) save(); };
    window.addEventListener('pagehide', save);
    document.addEventListener('visibilitychange', hidden);
    return () => {
      flush(false);
      pending.current = undefined;
      current.current = null;
      window.removeEventListener('pagehide', save);
      document.removeEventListener('visibilitychange', hidden);
    };
  }, [ticket]);

  const change = (text: string, immediate = false) => {
    if (!live()) return;
    latest.current = text;
    setEdit({ticket, text, failed: false});
    if (incognito !== false) return;
    pending.current = text;
    window.clearTimeout(timer.current);
    if (immediate) flush();
    else timer.current = window.setTimeout(() => flush(), 250);
  };
  const afterSave = (savedId: string | undefined, submitted?: string) => {
    if (!live() || !flush()) return;
    if (submitted !== undefined) {
      // A different tab might have changed the draft while generation was in flight.
      if (latest.current === submitted && (incognito !== false || read(key) === submitted)) change('', true);
    } else if (!conversation && savedId && incognito === false) {
      // Only the first successful save identifies the owner of a new composer.
      const text = latest.current;
      if (!text || read(key) !== text) return;
      try {
        const next = keyFor(asset, savedId);
        if (localStorage.getItem(next) !== null) return;
        localStorage.setItem(next, text);
        if (read(key) === text) localStorage.removeItem(key);
      } catch { /* Retain the unbound draft when promotion fails. */ }
    }
  };
  return { value, change, afterSave, flush, ready: incognito !== undefined, failed: edit?.ticket === ticket && edit.failed };
}
