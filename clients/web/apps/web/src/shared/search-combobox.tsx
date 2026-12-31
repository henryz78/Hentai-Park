import { useContext, useEffect, useId, useMemo, useRef, useState } from 'react';
import { domainOrder, keywordHistoryBuckets } from '@hentai-park/domain-model';
import { request } from '../api.js';
import { ActiveRoot, navigateClick } from '../app/app-context.js';
import { useSearchSuggestions } from './search-suggestions.js';
import { rememberLastSearch } from './recent-search.js';
import { SuggestionList } from './suggestion-list.js';
import { NavigationIcon } from '../browse-ui.js';
import { t } from '../i18n.js';
import { usePreferences } from '../preferences.js';
import {
  // 提供手动识别和翻译，联想由本组合框处理。
  SearchTools,
  SearchToolActions,
  // 仅在当前输入允许联网时请求联想。
  useSearchInputPrivacy,
} from '../search-tools.js';


export function SearchBox({
  navigate,
  initial = '',
  scope = 'all',
  source = '',
  view = 'grouped',
  savedConditions,
  historyCategory,
  suggestionSources,
  onSearch,
  scopeDescriptionId,
}: {
  navigate: (to: string) => void;
  initial?: string;
  scopeDescriptionId?: string;
  scope?: string;
  source?: string;
  view?: string;
  savedConditions?: (term: string) => URLSearchParams;
  historyCategory?: string;
  suggestionSources?: string[];
  onSearch: (query: string, keywords?: string[]) => void;
}) {
  const { incognito, allowSuggestions, recordInput } = useSearchInputPrivacy();
  const prefs = usePreferences();
  const [value, setValue] = useState(initial);
  useEffect(() => {
    if (!incognito) return;
    const clear = () => setValue('');
    const events = ['hp:before-navigate', 'hp:app-locked', 'popstate', 'pagehide'];
    for (const name of events) window.addEventListener(name, clear);
    return () => { for (const name of events) window.removeEventListener(name, clear); };
  }, [incognito]);
  const appliedId = useId();
  const toolsId = useId();
  const suggestionsId = useId();
  const [toolsOpen, setToolsOpen] = useState(false);
  const toolsButton = useRef<HTMLButtonElement>(null);
  const editingResults = initial.trim() !== '' && value.trim() !== initial.trim();
  const [composing, setComposing] = useState(false);
  const [focused, setFocused] = useState(false);
  const active = useContext(ActiveRoot);
  const wrapRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    setValue(initial);
  }, [initial, scope, source]);

  const [historyError, setHistoryError] = useState(false);
  const inSearch = location.pathname === '/search';
  useEffect(() => {
    if (!inSearch || initial || !active || !history.state?.focusSearch) return;
    const frame = requestAnimationFrame(() => {
      const { focusSearch, ...state } = history.state ?? {};
      if (!focusSearch || location.pathname !== '/search') return;
      history.replaceState(state, '');
      if (document.activeElement === document.body || document.activeElement?.id === 'page-content') {
        wrapRef.current?.querySelector('input')?.focus({ preventScroll: true });
      }
    });
    return () => cancelAnimationFrame(frame);
  }, [active, inSearch, source, initial]);
  const category = historyCategory ?? (inSearch ? new URLSearchParams(location.search).get('category') ?? '' : '');
  const bucket = source ? ['source',source] : domainOrder.includes(category) ? ['domain',category] : ['all'];
  const buckets = useMemo(() => {
    try { return keywordHistoryBuckets(prefs.settings.searchHistories, prefs.settings.searchHistory); }
    catch { return undefined; } // Leave malformed legacy data alone; searching itself still works.
  }, [prefs.settings.searchHistories,prefs.settings.searchHistory]);
  const canRemember = incognito === false && prefs.ready && Boolean(buckets);
  const historyItems = canRemember ? buckets?.[JSON.stringify(bucket)] ?? [] : [];
  const privateMode = useRef(incognito);
  privateMode.current = incognito;
  const editHistory = async (operation: 'remember'|'remove'|'clear', word?: string) => {
    if (incognito === true || (operation !== 'remember' && !canRemember)) return false;
    setHistoryError(false);
    try {
      const {saved} = await request<{saved:boolean}>('/api/v1/search/history/edit', {method:'POST',body:JSON.stringify({operation,word,bucket})});
      return saved;
    } catch { setHistoryError(true); return false; }
  };

  const recordHistory = (term: string, target = source) => {
    const clean = term.trim();
    if (!clean || privateMode.current === true) return;
    // A fast first submit may precede preference hydration. Only the server knows
    // whether it is an ordinary search; never put an unconfirmed term on disk.
    const route = inSearch ? new URLSearchParams(location.search) : undefined;
    const conditions = target === source ? savedConditions?.(clean) : undefined;
    rememberLastSearch(editHistory('remember', clean).then(saved => saved && privateMode.current === false), {
      q: clean, scope: target === source ? scope : 'all', source: target,
      view: target === source ? view : undefined,
      sources: target ? undefined : suggestionSources,
      category: !target ? route?.get('category') ?? undefined : undefined,
      mediaKind: target === source ? route?.get('mediaKind') ?? undefined : undefined,
      from: conditions?.get('from') ?? undefined, to: conditions?.get('to') ?? undefined,
      filters: conditions ? conditions.get('filters') ?? '' : undefined,
    });
  };

  const commitSearch = (queryValue: string, target = source) => {
    const clean = queryValue.trim();
    recordHistory(clean, target);
    setFocused(false);
    setToolsOpen(false);
    if (target && target !== source) {
      navigate('/search?' + new URLSearchParams({q: clean, scope: 'all', source: target}));
    } else onSearch(clean);
  };

  const requested = inSearch ? new URLSearchParams(location.search).getAll('sources') : [];
  const effectiveSource = source || (requested.length === 1 ? requested[0] : '');
  const selected = suggestionSources ?? (requested.length ? requested : undefined);
  const {suggestions, resolved} = useSearchSuggestions({
    term: active && (!suggestionSources || suggestionSources.length > 0) && allowSuggestions && scope !== 'metadata' && !composing && focused && !/\s$/.test(value)
      ? value.trim() : '',
    source,
    sources: selected && JSON.stringify(selected),
    category: !suggestionSources && category ? category : undefined,
    excluded: JSON.stringify(prefs.settings.aggregateExcluded),
  });

  useEffect(() => {
    if (!active) setFocused(false);
  }, [active]);

  useEffect(() => {
    const onPointerDown = (event: PointerEvent) => {
      if (wrapRef.current && event.target instanceof Node && !wrapRef.current.contains(event.target)) {
        setFocused(false);
      }
    };
    document.addEventListener('pointerdown', onPointerDown);
    return () => document.removeEventListener('pointerdown', onPointerDown);
  }, []);

  const showDropdown =
    focused && !composing && (resolved.length > 0 || suggestions.length > 0 || (!value.trim() && historyItems.length > 0));

  const tools = {
    keyword: composing ? '' : value,
    source: effectiveSource,
    navigate,
    search: (keyword: string, keywords?: string[]) => {
      recordHistory(keyword);
      setFocused(false);
      setToolsOpen(false);
      onSearch(keyword, keywords);
    },
  };

  return (
    <div ref={wrapRef} className="search-combobox-wrap"
      onBlur={event => {
        if (!event.currentTarget.contains(event.relatedTarget)) setFocused(false);
      }}
      onKeyDown={event => {
        if (composing || event.nativeEvent.isComposing) return;
        const input = wrapRef.current?.querySelector('input');
        if (showDropdown && (event.key === 'ArrowDown' || event.key === 'ArrowUp')) {
          const options = Array.from(event.currentTarget.querySelectorAll<HTMLElement>(
            '.search-combobox-dropdown :is(a[href],button:not(:disabled))',
          ));
          if (!options.length) return;
          event.preventDefault();
          const index = options.indexOf(event.target as HTMLElement);
          const next = index < 0 && event.key === 'ArrowUp' ? options.length - 1 : index + (event.key === 'ArrowDown' ? 1 : -1);
          (options[next] ?? input)?.focus();
        } else if (event.key === 'Escape' && showDropdown) {
          event.preventDefault();
          event.stopPropagation();
          input?.focus();
          setFocused(false);
        } else if (!composing && event.key === 'Escape' && toolsOpen) {
          event.preventDefault();
          setToolsOpen(false);
          toolsButton.current?.focus();
        }
      }}>
      <form
        className="search-box"
        role="search"
        onSubmit={(event) => {
          event.preventDefault();
          if (composing) return;
          commitSearch(value);
        }}
      >
        <NavigationIcon name="/search" />
        <input
          aria-controls={showDropdown ? suggestionsId : undefined}
          aria-expanded={showDropdown}
          aria-haspopup="dialog"
          role="combobox"
          value={value}
          onFocus={() => { setFocused(true); setToolsOpen(false); }}
          onCompositionStart={() => setComposing(true)}
          onCompositionEnd={() => setComposing(false)}
          onChange={(event) => { recordInput(); setFocused(true); setValue(event.target.value); }}
          placeholder={source ? t('在此站点搜索') : t('搜索作品、标签或番号')}
          aria-label={t('搜索关键词')}
          aria-describedby={[scopeDescriptionId, editingResults && appliedId].filter(Boolean).join(' ') || undefined}
          enterKeyHint="search"
          autoComplete="off"
        />
        {value ? (
          <button
            type="button"
            className="chip ghost-button"
            aria-label={t('清除输入')}
            onClick={() => {
              setValue('');
              wrapRef.current?.querySelector('input')?.focus();
            }}
          >
            ×
          </button>
        ) : null}
        {inSearch && (
          <button type="button" className="chip ghost-button search-tools-toggle" ref={toolsButton}
            aria-label={t('建议、链接解析与多语言搜索')} title={t('建议、链接解析与多语言搜索')}
            aria-controls={toolsId} aria-expanded={toolsOpen}
            onClick={() => { setFocused(false); setToolsOpen(open => !open); }}>
            <NavigationIcon name="translate" />
          </button>
        )}
        <button className="primary-link" type="submit">
          {t('搜索')}
        </button>
        {!inSearch && <SearchTools {...tools} />}
      </form>
      {editingResults && <p className="applied-search" id={appliedId}>
        {t('当前结果')} · <bdi>{initial}</bdi>
      </p>}
      {inSearch && <div id={toolsId} className="search-tools" hidden={!toolsOpen}>
        <strong>{t('建议、链接解析与多语言搜索')}</strong>
        {toolsOpen && <SearchToolActions {...tools} />}
      </div>}
      {historyError ? <p role="alert">{t('请求失败，请稍后重试。')}</p> : null}

      {showDropdown ? (
        <div id={suggestionsId} className="search-combobox-dropdown" role="dialog" aria-label={t('搜索建议')}>
          {resolved.map((item, idx) =>
            item.href ? (
              <a
                key={idx}
                href={item.href}
                className="search-resolve-banner"
                onClick={(e) => {
                  setFocused(false);
                  navigateClick(e, navigate, item.href!);
                }}
              >
                <span>
                  {t('直达内容')} · {item.source} · {item.workId ?? item.type}
                </span>
                <span>→</span>
              </a>
            ) : null,
          )}

          {!value.trim() && historyItems.length > 0 ? (
            <section onMouseDown={event => {
              // WebKit can blur the input and close the dropdown before the history button receives its click.
              if (event.button === 0 && event.target instanceof Element && event.target.closest('button')) {
                event.preventDefault();
              }
            }}>
              <div className="section-header" style={{ marginBottom: 8 }}>
                <small className="muted">{t('最近搜索')}</small>
                <button
                  type="button"
                  className="chip ghost-button"
                  onClick={() => void editHistory('clear')}
                >
                  {t('清空')}
                </button>
              </div>
              <div className="tag-row" style={{ margin: 0 }}>
                {historyItems.map((term) => (
                  <span key={term} className="removable-chip">
                    <button type="button" className="chip" onClick={() => commitSearch(term)}>{term}</button>
                    <button type="button" className="chip" aria-label={t('删除')+' '+term} onClick={() => void editHistory('remove', term)}>×</button>
                  </span>
                ))}
              </div>
            </section>
          ) : null}

          {suggestions.length > 0 && <SuggestionList items={suggestions} choose={commitSearch} />}
        </div>
      ) : null}
    </div>
  );
}
