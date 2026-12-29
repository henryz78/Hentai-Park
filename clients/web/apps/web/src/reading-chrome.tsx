import { createContext, useCallback, useContext, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { t } from './i18n.js';

const ReadingContext = createContext({ mobile: false, open: false, settings: false, toggleSettings: () => {}, toggle: () => {} });
export const useReadingChrome = () => useContext(ReadingContext);
const compact = '(max-width: 839px)';

/** Measure only the overlay. The reading surface keeps its dimensions when the tools open. */
export function ReadingChrome({active, children}: {active: boolean; children: ReactNode}) {
  const [narrow, setNarrow] = useState(() => matchMedia(compact).matches);
  const [open, setOpen] = useState(false);
  const [settings, setSettings] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);
  const shell = useRef<HTMLDivElement>(null);
  const mobile = active && narrow;
  const toggle = useCallback(() => {
    if (open) trigger.current?.focus({preventScroll: true});
    setSettings(false);
    setOpen(!open);
  }, [open]);

  const toggleSettings = useCallback(() => {
    setSettings(value => !value);
  }, []);
  useLayoutEffect(() => {
    if (mobile && open) {
      const selector = settings ? '.reader-panel-heading button' : '.reader-tools summary';
      shell.current?.querySelector<HTMLElement>(selector)?.focus({ preventScroll: true });
    }
  }, [mobile, open, settings]);

  useEffect(() => {
    const media = matchMedia(compact);
    const change = () => setNarrow(media.matches);
    media.addEventListener('change', change);
    return () => media.removeEventListener('change', change);
  }, []);
  useEffect(() => {
    if (!mobile || !open) return;
    const close = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !event.defaultPrevented && !document.querySelector('dialog[open]')) {
        if (settings) toggleSettings();
        else toggle();
      }
    };
    window.addEventListener('keydown', close);
    return () => window.removeEventListener('keydown', close);
  }, [mobile, open, settings, toggle, toggleSettings]);

  useLayoutEffect(() => {
    const root = shell.current;
    if (!root || !mobile || !open) return;
    const top = root.querySelector<HTMLElement>(':scope > .reader-top');
    const navigation = root.querySelector<HTMLElement>(':scope > nav.reader-controls:not(.chapter-footer)');
    const pagination = root.querySelector<HTMLElement>('.image-reader-pagination');
    const measure = () => {
      root.style.setProperty('--reader-top-height', (top?.offsetHeight ?? 0) + 'px');
      root.style.setProperty('--reader-nav-height', (navigation?.offsetHeight ?? 0) + 'px');
      root.style.setProperty('--reader-bottom-height', Math.max(44, pagination?.offsetHeight ?? 0) + 'px');
    };
    const resize = new ResizeObserver(measure);
    for (const el of [top, navigation, pagination]) if (el) resize.observe(el);
    measure();
    return () => resize.disconnect();
  }, [mobile, open, children]);

  return (
    <ReadingContext.Provider value={{mobile, open, settings, toggleSettings, toggle}}>
      <div ref={shell} className={mobile ? 'mobile-reading-shell' : 'reading-shell'} data-controls-open={open} data-settings-open={settings}>
        {children}
        {mobile && (
          <button ref={trigger} type="button" className="mobile-reading-trigger" aria-expanded={open}
            onClick={toggle} aria-label={t(open ? '收起阅读工具' : '打开阅读工具')} title={t('阅读工具')}>
            <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7" aria-hidden="true">
              <path d="M4 6h16M4 12h16M4 18h16"/>
            </svg>
          </button>
        )}
      </div>
    </ReadingContext.Provider>
  );
}
