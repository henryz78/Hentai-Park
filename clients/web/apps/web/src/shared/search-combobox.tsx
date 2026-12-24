import { useContext, useEffect, useMemo, useRef, useState } from 'react';
import { domainOrder, keywordHistoryBuckets } from '@hentai-park/domain-model';
import { request } from '../api.js';
import { ActiveRoot, navigateClick, searchSelectionQuery } from '../app/app-context.js';
import { useSearchSuggestions } from './search-suggestions.js';
import { SuggestionList } from './suggestion-list.js';
import { NavigationIcon } from '../browse-ui.js';
import { t } from '../i18n.js';
import { usePreferences } from '../preferences.js';
import {
  // 提供手动识别和翻译，联想由本组合框处理。
  SearchTools,
  // 仅在当前输入允许联网时请求联想。
  useSearchInputPrivacy,
} from '../search-tools.js';


export function SearchBox({
  navigate,
  initial = '',
  scope = 'all',
  source = '',
  view = 'grouped',
  filters = '',
  historyCategory,
  suggestionSources,
  onSearch,
}: {
  navigate: (to: string) => void;
  initial?: string;
  scope?: string;
  source?: string;
  view?: string;
  filters?: string;
  historyCategory?: string;
  suggestionSources?: string[];
  onSearch?: (query: string) => void;
}) {
  const { incognito, allowSuggestions, recordInput } = useSearchInputPrivacy();
  const prefs = usePreferences();
  const [value, setValue] = useState(initial);
  const [composing, setComposing] = useState(false);
  const [focused, setFocused] = useState(false);
  const active = useContext(ActiveRoot);
  const wrapRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    setValue(initial);
  }, [initial, scope, source, view]);

  const [historyError, setHistoryError] = useState(false);
  const inSearch = location.pathname === '/search';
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
      if (saved) window.dispatchEvent(new Event('hp:invalidate'));
      return saved;
    } catch { setHistoryError(true); return false; }
  };

  const recordHistory = (term: string, target = source) => {
    const clean = term.trim();
    if (!clean || privateMode.current === true) return;
    // A fast first submit may precede preference hydration. Only the server knows
    // whether it is an ordinary search; never put an unconfirmed term on disk.
    void editHistory('remember', clean).then(saved => {
      if (!saved || privateMode.current !== false) return;
      try { sessionStorage.setItem('hp-last-search', JSON.stringify({ q: clean, scope, source: target, view: target === source ? view : 'grid', filters: target === source ? filters : '' })); }
      catch { /* Optional sessionStorage */ }
    });
  };

  const commitSearch = (queryValue: string, target = source) => {
    const clean = queryValue.trim();
    recordHistory(clean, target);
    setFocused(false);
    if (target && target !== source) {
      navigate('/search?' + new URLSearchParams({q: clean, scope: 'all', source: target, view: 'grid'}));
    } else if (onSearch) onSearch(clean);
    else {
      navigate(
        '/search?q=' +
          encodeURIComponent(clean) +
          '&scope=' +
          encodeURIComponent(scope) +
          '&source=' +
          encodeURIComponent(source) +
          '&view=' +
          encodeURIComponent(view) + (inSearch ? searchSelectionQuery() : ''),
      );
    }
  };

  const requested = inSearch ? new URLSearchParams(location.search).getAll('sources') : [];
  const effectiveSource = source || (requested.length === 1 ? requested[0] : '');
  const selected = suggestionSources ?? (requested.length ? requested : undefined);
  const {suggestions, resolved} = useSearchSuggestions({
    term: active && allowSuggestions && scope !== 'metadata' && !composing && focused && !/\s$/.test(value)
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

  return (
    <div ref={wrapRef} className="search-combobox-wrap"
      onBlur={event => {
        if (!event.currentTarget.contains(event.relatedTarget)) setFocused(false);
      }}
      onKeyDown={event => {
        if (!composing && event.key === 'Escape' && showDropdown) {
          event.preventDefault();
          setFocused(false);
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
          value={value}
          onFocus={() => setFocused(true)}
          onCompositionStart={() => setComposing(true)}
          onCompositionEnd={() => setComposing(false)}
          onChange={(event) => { recordInput(); setFocused(true); setValue(event.target.value); }}
          placeholder={t('搜索作品、标签或番号')}
          aria-label={t('搜索关键词')}
          autoComplete="off"
        />
        {value ? (
          <button
            type="button"
            className="chip ghost-button"
            aria-label={t('清除输入')}
            onClick={() => {
              setValue('');
            }}
          >
            ×
          </button>
        ) : null}
        <button className="primary-link" type="submit">
          {t('搜索')}
        </button>
        <SearchTools
          keyword={composing ? '' : value}
          source={effectiveSource}
          navigate={navigate}
          search={(keyword, keywords) => {
            recordHistory(keyword);
            setFocused(false);
            navigate(
              '/search?q=' +
                encodeURIComponent(keyword) +
                '&scope=' +
                encodeURIComponent(scope) +
                '&source=' +
                encodeURIComponent(source) +
                '&filters=' +
                encodeURIComponent(filters) +
                (keywords ? '&keywords=' + encodeURIComponent(JSON.stringify(keywords)) : '') +
                searchSelectionQuery(),
            );
          }}
        />
      </form>
      {historyError ? <p role="alert">{t('请求失败，请稍后重试。')}</p> : null}

      {showDropdown ? (
        <div className="search-combobox-dropdown" role="group" aria-label={t('搜索建议')}>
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
            <section>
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
                  <span key={term}>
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
