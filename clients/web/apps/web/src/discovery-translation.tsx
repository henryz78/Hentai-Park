import { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react';
import { confirmAction, showToast } from '@hentai-park/design-system';
import { translateContent } from './content-translation.js';
import { t, useLanguage } from './i18n.js';
import { PreferenceSettingsContext, usePreferences } from './preferences.js';

export function useDiscoveryTranslation() {
  const prefs = usePreferences();
  const [manual, setManual] = useState<boolean>();
  const [attempt, setAttempt] = useState(0);
  const reported = useRef(false);
  const enabled = prefs.settings.contentTranslationEnabled === true && (manual ?? prefs.settings.autoTranslateContent === true);
  const failed = useCallback(() => {
    if (manual && !reported.current) showToast(t('翻译失败，原文仍可使用。'), 'danger');
    reported.current = true;
  }, [manual]);
  const start = async () => {
    if (prefs.settings.contentTranslationEnabled !== true) {
      if (!await confirmAction({
        title: t('启用内容和多语言搜索翻译'),
        description: t('手动或自动翻译时，文字会发送至 Google 翻译。若遇限流或连接故障，文字会发送至微软翻译。原文始终保留。'),
        confirmLabel: t('翻译当前页面'),
      })) return;
      await prefs.save({contentTranslationEnabled: true});
    }
    reported.current = false;
    setManual(true);
    setAttempt(n => n + 1);
  };
  return {enabled, manual, attempt, failed, start, original: () => setManual(false), ready: prefs.ready && !prefs.busy};
}

export const DiscoveryTranslation = createContext<ReturnType<typeof useDiscoveryTranslation> | null | undefined>(undefined);

const silent = () => {};
export function useContentDisplay() {
  const page = useContext(DiscoveryTranslation);
  const settings = useContext(PreferenceSettingsContext);
  // An explicit null disables translation in the site directory.
  return page ?? {
    enabled: page === undefined && settings.contentTranslationEnabled === true && settings.autoTranslateContent === true,
    attempt: 0, failed: silent,
  };
}

export function isRemoteSource(source: string) {
  return !!source && !['local', '_local', 'tavern-session'].includes(source);
}

function isContentText(text: string) {
  const value = text.trim();
  return /\p{L}/u.test(value)
    && !/^(?:[a-z][a-z0-9+.-]*:\/\/|magnet:|mailto:|www\.)/i.test(value)
    && !/^(?:v?\d+(?:\.\d+)+|[a-z]{2,12}[-_]\d{2,8}[a-z]?)$/i.test(value)
    && !/\.(?:zip|rar|7z|epub|pdf|txt|mp[34]|m4[av]|mkv|avi|webm|wav|flac|jpe?g|png|webp|gif|srt|vtt)$/i.test(value);
}

export function DiscoveryTitle({text, source}: {text: string; source?: string}) {
  const translation = useContentDisplay();
  return translation.enabled && (source === undefined || isRemoteSource(source)) && isContentText(text)
    ? <VisibleTitle key={text} text={text} attempt={translation.attempt} failed={translation.failed} />
    : <>{text}</>;
}

function VisibleTitle({text, attempt, failed}: {text: string; attempt: number; failed: () => void}) {
  const node = useRef<HTMLSpanElement>(null);
  const [visible, setVisible] = useState(false);
  const locale = useLanguage();
  const [result, setResult] = useState<{locale: string; title: string}>();
  const lastFailure = useRef<{locale: string; attempt: number} | undefined>(undefined);
  useEffect(() => {
    if (!node.current) return;
    let inView = false;
    const update = () => setVisible(inView && !document.hidden);
    const observer = new IntersectionObserver(entries => {
      inView = entries.some(entry => entry.isIntersecting && entry.intersectionRatio > 0);
      update();
    });
    observer.observe(node.current);
    document.addEventListener('visibilitychange', update);
    return () => {
      observer.disconnect();
      document.removeEventListener('visibilitychange', update);
    };
  }, []);
  useEffect(() => {
    if (!visible || !text.trim() || result?.locale === locale ||
        (lastFailure.current?.locale === locale && lastFailure.current.attempt === attempt)) return;
    const controller = new AbortController();
    void translateContent(text, locale, controller.signal).then(title => {
      if (!controller.signal.aborted) setResult({locale, title});
    }).catch(() => {
      if (!controller.signal.aborted) {
        lastFailure.current = {locale, attempt};
        failed();
      }
    });
    return () => controller.abort();
  }, [visible, text, locale, attempt, failed, result]);
  return <span ref={node}>{result?.locale === locale ? result.title : text}</span>;
}
