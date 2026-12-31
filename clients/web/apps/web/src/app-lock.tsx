import { createContext, useEffect, useLayoutEffect, useRef, useState, type FormEvent, type ReactNode } from 'react';
import { StatusMessage } from '@hentai-park/design-system';
import { api, request } from './api.js';
import { suspendMedia } from './media-session.js';
import { tabId } from './native.js';
import { t } from './i18n.js';
import { errorMessage } from './page-ui.js';

export const AppLocked = createContext(false);

/**
 * Non-destructive App Lock overlay: keeps <App /> mounted underneath so reading position,
 * video playback state, form drafts, and cached shelves are never destroyed when locked.
 */
export function AppLockGate({ initialLocked = false, onUnlock, children }: { initialLocked?: boolean; onUnlock?: () => void; children: ReactNode }) {
  const [locked, setLocked] = useState(initialLocked);
  const [pin, setPin] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const overlay = useRef<HTMLDialogElement>(null);
  const revision = useRef(0);

  useLayoutEffect(() => {
    const dialog = overlay.current;
    if (!locked || !dialog) return;
    // A fixed overlay cannot cover a native confirmation already in the top layer.
    // Preserve that dialog and its draft, even when a pending request opens it later.
    let opener = document.activeElement;
    const present = () => {
      if (!dialog.contains(document.activeElement)) opener = document.activeElement;
      if (dialog.open) dialog.close();
      dialog.showModal();
      dialog.querySelector('input')?.focus({ preventScroll: true });
    };
    present();
    const observer = new MutationObserver(records => {
      if (records.some(({ target }) => target !== dialog &&
        target instanceof HTMLDialogElement && target.matches(':modal'))) present();
    });
    observer.observe(document.body, { subtree: true, attributes: true, attributeFilter: ['open'] });
    return () => {
      observer.disconnect();
      dialog.close();
      // Removal and clearing inert can finish after native focus restoration runs.
      queueMicrotask(() => {
        if (document.activeElement === document.body && opener instanceof HTMLElement &&
            opener.isConnected && !opener.closest('[inert]')) opener.focus({ preventScroll: true });
      });
    };
  }, [locked]);

  useEffect(() => {
    const refresh = () => {
      const requestRevision = ++revision.current;
      void api.session
        .get()
        .then((s) => {
          if (revision.current !== requestRevision) return;
          if (!s.authenticated) window.dispatchEvent(new Event('hp:unauthorized'));
          else {
            if (s.locked) suspendMedia();
            setLocked(s.locked === true);
          }
        })
        .catch(() => {});
    };
    const activity = () => {
      void request('/api/v1/session/activity', {
        method: 'POST',
        body: JSON.stringify({ tabId, visible: !document.hidden }),
        keepalive: true,
      })
        .then(() => {
          if (!document.hidden) refresh();
        })
        .catch(() => {});
    };
    const onLocked = () => {
      revision.current++;
      suspendMedia();
      setLocked(true);
    };
    window.addEventListener('hp:app-locked', onLocked);
    activity();
    const timer = setInterval(() => {
      if (!document.hidden) activity();
      else refresh();
    }, 15000);
    document.addEventListener('visibilitychange', activity);
    window.addEventListener('focus', activity);
    return () => {
      clearInterval(timer);
      window.removeEventListener('hp:app-locked', onLocked);
      document.removeEventListener('visibilitychange', activity);
      window.removeEventListener('focus', activity);
    };
  }, []);

  const unlock = async (event: FormEvent) => {
    event.preventDefault();
    if (!pin.trim() || busy) return;
    setBusy(true);
    setError('');
    try {
      const next = await api.session.unlock(pin.trim());
      revision.current++;
      setPin('');
      setLocked(next.locked === true);
      if (!next.locked) onUnlock?.();
      window.dispatchEvent(new Event('hp:resume-read'));
    } catch (reason) {
      setError(errorMessage(reason));
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <div aria-hidden={locked || undefined} inert={locked || undefined}>
        <AppLocked.Provider value={locked}>{children}</AppLocked.Provider>
      </div>
      {locked ? (
        <dialog ref={overlay} className="app-lock-overlay" aria-label={t('应用锁')}
          onCancel={(event) => event.preventDefault()} onKeyDown={(event) => event.stopPropagation()}>
          <form className="app-lock-card" onSubmit={(e) => void unlock(e)}>
            <h1>{t('实例已锁定')}</h1>
            <p className="muted">{t('输入应用锁 PIN（或实例访问凭据）继续浏览，已打开的页面状态将完整保留。')}</p>
            <label>
              <span className="sr-only">{t('应用锁 PIN')}</span>
              <input
                type="password"
                required
                autoComplete="current-password"
                placeholder={t('输入应用锁 PIN')}
                value={pin}
                onChange={(e) => setPin(e.target.value)}
              />
            </label>
            {error ? <StatusMessage tone="danger" title={t('解锁失败')}>{error}</StatusMessage> : null}
            <div className="action-row" style={{ justifyContent: 'flex-end', margin: 0 }}>
              <button type="submit" className="primary-link" disabled={busy || !pin.trim()}>
                {busy ? t('正在解锁…') : t('解锁')}
              </button>
            </div>
          </form>
        </dialog>
      ) : null}
    </>
  );
}
