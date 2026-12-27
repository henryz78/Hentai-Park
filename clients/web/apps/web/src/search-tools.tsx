import { useEffect, useRef, useState } from 'react';
import { languages } from '@hentai-park/domain-model';
import { api, request } from './api.js';
import { languageNames, t } from './i18n.js';
// 实例无痕状态可能先于偏好刷新，通过共享状态停止输入联想。
import { useSharedState } from './native.js';
import { usePreferences } from './preferences.js';

/** 组合框和站内筛选共用授权。退出无痕或开启设置后，等下次输入再联网。 */
export function useSearchInputPrivacy() {
  const prefs = usePreferences();
  const { incognito } = useSharedState();
  const privateMode = incognito !== false || !prefs.ready || prefs.settings.incognito === true;
  const enabled = !privateMode && prefs.settings.onlineSearchSuggestions === true;
  const [typed, setTyped] = useState(false);
  useEffect(() => { if (!enabled) setTyped(false); }, [enabled]);
  return { incognito, allowSuggestions: enabled && typed, recordInput: () => setTyped(enabled) };
}

type Candidate = { source: string; type: string; workId?: string; href?: string; url?: string };
type SearchToolProps = {
  keyword: string;
  source: string;
  navigate: (href: string) => void;
  search: (keyword: string, keywords?: string[]) => void;
};

export function SearchTools(props: SearchToolProps) {
  return <details className="search-tools">
    <summary>{t('建议、链接解析与多语言搜索')}</summary>
    <SearchToolActions {...props} />
  </details>;
}

export function SearchToolActions({ keyword, source, navigate, search }: SearchToolProps) {
  const prefs = usePreferences();
  const [caps, setCaps] = useState<Record<string, unknown>>({});
  const [candidates, setCandidates] = useState<Candidate[]>([]);
  const [locales, setLocales] = useState(['en', 'ja']);
  const [words, setWords] = useState<string[]>([]);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const active = useRef<AbortController | undefined>(undefined);

  useEffect(() => {
    const targets = prefs.settings.translateTargets;
    if (prefs.ready && Array.isArray(targets)) {
      setLocales(targets.map(value => Object.entries(languages).find(([, item]) => item.translationId === value)?.[0] ?? value));
    }
  }, [prefs.ready, prefs.settings.translateTargets]);

  useEffect(() => {
    setCaps({});
    if (!source) return;
    const abort = new AbortController();
    void api.source(source, abort.signal).then(value => {
      if (!abort.signal.aborted) setCaps((value.manifest?.capabilities ?? {}) as Record<string, unknown>);
    }).catch(() => {});
    return () => abort.abort();
  }, [source]);

  useEffect(() => {
    setBusy(false);
    setWords([]);
    setCandidates([]);
    setError('');
    return () => active.current?.abort();
  }, [keyword, source]);

  const run = async (action: (signal: AbortSignal) => Promise<void>) => {
    active.current?.abort();
    const abort = new AbortController();
    active.current = abort;
    setBusy(true);
    setError('');
    try {
      await action(abort.signal);
    } catch (reason) {
      if (!abort.signal.aborted) setError(reason instanceof Error ? reason.message : String(reason));
    } finally {
      if (active.current === abort) setBusy(false);
    }
  };

  const resolve = async (signal: AbortSignal) => {
    const result = await request<{ items: Candidate[] }>('/api/v1/search/resolve', {
      method: 'POST', body: JSON.stringify({ input: keyword, source: source || undefined }), signal,
    });
    if (signal.aborted) return;
    setCandidates(result.items);
    if (!result.items.length) setError(t('没有识别到可打开的站点内容。'));
  };

  const random = async (signal: AbortSignal) => {
    const result = await request<{ href: string }>('/api/v1/sources/' + encodeURIComponent(source) + '/random', {
      method: 'POST', body: '{}', signal,
    });
    if (!signal.aborted) navigate(result.href);
  };

  const translate = async (signal: AbortSignal) => {
    const result = await request<{ translations: Record<string, string>; failed: number }>('/api/v1/search/translate', {
      method: 'POST', body: JSON.stringify({ text: keyword, locales, confirmed: true }), signal,
    });
    if (signal.aborted) return;
    setWords([...new Set([keyword, ...Object.values(result.translations)])].slice(0, 8));
    if (result.failed) setError(t('部分语言翻译失败，已保留成功结果和原词。'));
  };

  return <>
    <div className="action-row">
      <button className="chip" type="button" disabled={busy || !keyword.trim()} onClick={() => void run(resolve)}>
        {t('识别链接或编号')}
      </button>
      {source && caps.random === true && (
        <button className="chip" type="button" disabled={busy} onClick={() => void run(random)}>{t('随机作品')}</button>
      )}
    </div>
    {candidates.length > 0 && <ul>{candidates.map((item, index) => (
      <li key={index}>
        {item.href ? (
          <a href={item.href} onClick={event => { event.preventDefault(); navigate(item.href!); }}>
            {item.source} · {item.workId ?? item.type}
          </a>
        ) : item.url ? (
          <a href={item.url} target="_blank" rel="noreferrer">{item.source} · {t('打开外部链接')}</a>
        ) : null}
      </li>
    ))}</ul>}
    <fieldset>
      <legend>{t('翻译关键词后合并搜索')}</legend>
      <p>{t('点击翻译后，关键词会发送至 Google 翻译。若遇限流或连接故障，关键词会发送至微软翻译。原词和筛选条件会保留。')}</p>
      {Object.entries(languages).map(([locale, info]) => (
        <label key={locale}>
          <input type="checkbox" checked={locales.includes(locale)} disabled={busy}
            onChange={event => {
              const next = event.target.checked ? [...locales, locale] : locales.filter(item => item !== locale);
              setLocales(next);
              setWords([]);
              void prefs.save({ translateTargets: next.map(value => languages[value as keyof typeof languages]?.translationId ?? value) });
            }} />
          {languageNames[locale] ?? info.name}
        </label>
      ))}
      <button className="chip" type="button" disabled={busy || !keyword.trim() || !locales.length} onClick={() => void run(translate)}>
        {t('翻译关键词')}
      </button>
      {words.length > 0 && <>
        <div className="tag-row">{words.map(word => (
          <button className="chip" type="button" key={word} onClick={() => search(word)}>{word}</button>
        ))}</div>
        <button className="primary-link" type="button" onClick={() => search(keyword, words)}>{t('合并搜索这些关键词')}</button>
      </>}
    </fieldset>
    {busy && <button className="chip" type="button" onClick={() => { active.current?.abort(); setBusy(false); }}>{t('取消')}</button>}
    {error && <p role="alert">{error}</p>}
  </>;
}
