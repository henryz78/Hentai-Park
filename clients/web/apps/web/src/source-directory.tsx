import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { AdaptiveSheet, StatusMessage } from '@hentai-park/design-system';
import { api } from './api.js';
import { pluginText, t } from './i18n.js';
import { useChoiceLabel } from './language-tools.js';
import { errorMessage } from './page-ui.js';
import { focusBrowseAnchor, onScrollIntent, useBackDismissable } from './native.js';
import { resetDependents } from './shared/filter-dependencies.js';
import {
  choiceRequest, directoryFields, loadChoices, selectedValues, type Choices, type DirectoryFeed,
  type Draft, type SourceFilterDeclaration, type useVerifiedFilters,
} from './shared/source-options.js';

export function FilterCheckStatus({ check, edit, label }: {
  check: ReturnType<typeof useVerifiedFilters>; edit: () => void; label: string;
}) {
  if (check.checking) return <p role="status">{t('正在加载选项')}</p>;
  if (!check.issue) return null;
  return <StatusMessage tone="warning" title={check.issue.failed ? t('选项加载失败') : t('已失效的选项')}>
    <div className="action-row">
      <button className="chip" type="button" onClick={edit}>{label}</button>
      <button className="chip" type="button" onClick={check.retry}>{t('重试')}</button>
    </div>
  </StatusMessage>;
}

export function DirectoryLabel({ source, manifest, field, value, choices }: {
  source: string; manifest: Record<string, unknown>; field: SourceFilterDeclaration; value: unknown; choices?: Choices;
}) {
  const label = useChoiceLabel(source);
  const selected = selectedValues(field, value);
  const raw = choices ?? field.values ?? field.options ?? [];
  const names = selected.flatMap(v => {
    const choice = raw.find(item => item.value === v);
    if (!choice) return [];
    return [label(field.key, choice.label, field.dynamic ? choice.label : pluginText(manifest, choice.label))];
  });
  const caption = value === undefined ? pluginText(manifest, field.label)
    : !selected.length ? t('全部') : names.length > 2 ? t('已选 {count}', { count: names.length })
    : names.join(' · ') || pluginText(manifest, field.label);
  return <>{t('站点目录')} · {caption}</>;
}

type DisplayChoice = NonNullable<SourceFilterDeclaration['values']>[number] & { original?: string };

function matchesChoice(option: DisplayChoice, term: string) {
  return option.label.toLocaleLowerCase().includes(term) || option.original?.toLocaleLowerCase().includes(term);
}

function MultiSourceFilter({ label, options, value, onChange }: {
  label: string;
  options: DisplayChoice[];
  value: unknown;
  onChange: (next: unknown[]) => void;
}) {
  const [search, setSearch] = useState('');
  const [sheetHost, setSheetHost] = useState<Element | null>(null);
  const lookup = useRef<HTMLInputElement>(null);
  const selected = Array.isArray(value) ? value : [];
  const close = () => { setSheetHost(null); setSearch(''); };
  useBackDismissable(Boolean(sheetHost), close);
  useLayoutEffect(() => {
    const sheet = lookup.current?.closest('dialog');
    if (!sheet) return;
    // A shorter list should not move the field under the user's finger or keyboard.
    sheet.style.setProperty('--choice-height', sheet.offsetHeight + 'px');
    const viewport = window.visualViewport;
    if (!viewport) return;
    const position = () => {
      const inset = Math.max(0, window.innerHeight - viewport.height - viewport.offsetTop);
      sheet.style.setProperty('--choice-inset', inset + 'px');
      sheet.style.setProperty('--choice-available', viewport.height + 'px');
    };
    position();
    viewport.addEventListener('resize', position);
    viewport.addEventListener('scroll', position);
    return () => {
      viewport.removeEventListener('resize', position);
      viewport.removeEventListener('scroll', position);
    };
  }, [sheetHost]);
  const long = options.length > 8;
  const term = search.trim().toLocaleLowerCase();
  const visible = term ? options.filter(option => matchesChoice(option, term)) : options;
  const choices = (!long || sheetHost) && <div className="multi-pill-group">
    {!visible.length && <span role="status">{term ? t('没有结果') : t('暂无内容')}</span>}
    {visible.map(option => {
      const active = selected.includes(option.value);
      return <button key={JSON.stringify(option.value)} type="button" className={`chip ${active ? 'active' : ''}`}
        aria-pressed={active} onClick={() => onChange(active
          ? selected.filter(v => v !== option.value)
          : [...selected, option.value])}>
        {active && <svg width="16" height="16" viewBox="0 0 16 16" aria-hidden="true">
          <path d="m2 8 4 4 8-8" stroke="currentColor" strokeWidth="2" fill="none" />
        </svg>}
        {option.label}
      </button>;
    })}
  </div>;
  if (!long) return <fieldset className="source-multi-filter">
    <legend>{label}</legend>
    {choices}
  </fieldset>;

  const hint = t('在{category}中搜索', { category: label });
  const count = t('已选 {count}', { count: selected.length });
  const single = selected.length === 1 && options.find(option => option.value === selected[0]);
  return <>
    <button className="chip source-group-trigger" type="button" aria-haspopup="dialog"
      onClick={event => {
        event.currentTarget.focus({ preventScroll: true });
        setSheetHost(event.currentTarget.closest('.app-shell') ?? document.body);
      }}>
      <span>{label}</span>
      <span>{single ? single.label : selected.length ? count : t('全部')}</span>
      <svg width="16" height="16" viewBox="0 0 16 16" aria-hidden="true">
        <path d="m4 6 4 4 4-4" fill="none" stroke="currentColor" strokeWidth="1.5" />
      </svg>
    </button>
    {/* Keep Enter in this local lookup outside the enclosing source query form. */}
    {sheetHost && createPortal(
      <AdaptiveSheet open title={label} closeLabel={t('完成')} onClose={close}>
        <div className="source-group-choices">
          <input ref={lookup} type="search" autoComplete="off" aria-label={hint} placeholder={hint}
            value={search} onChange={event => setSearch(event.currentTarget.value)} />
          <div className="source-group-status">
            <span role="status">{count}</span>
            <button type="button" className="chip" disabled={!selected.length}
              onClick={() => onChange([])}>{t('清除本组')}</button>
          </div>
          {choices}
        </div>
      </AdaptiveSheet>, sheetHost)}
  </>;
}

type ChoiceProps = {
  source: string;
  manifest: Record<string, unknown>;
  scope: 'feed' | 'search';
  feed?: string;
  item: SourceFilterDeclaration;
  values: Draft;
  keyword?: string;
  blocked: boolean;
  revision: string;
  implicit?: boolean;
  value: unknown;
  onChange: (value: unknown, enter?: boolean) => void;
  onValidity: (key: string, revision: string, valid: boolean, verified: boolean) => void;
  directory?: { search: string; setSearch: (text: string) => void; disabled: boolean };
};

// A selection or a local text search never changes the upstream candidates.
export function SourceChoices({
  source, manifest, scope, feed, item, values, keyword, blocked, revision, implicit, value, onChange, onValidity, directory,
}: ChoiceProps) {
  const [result, setResult] = useState<{ id: string; options?: Choices; error?: string }>();
  const [attempt, setAttempt] = useState(0);
  const choiceLabel = useChoiceLabel(source);
  const input = choiceRequest(item, values, feed, keyword);
  const request = !blocked && input;
  const ready = Boolean(request);
  const id = JSON.stringify([source, request, attempt]);
  const dynamic = Boolean(item.dynamic);
  useEffect(() => {
    if (!dynamic || !request) return;
    const control = new AbortController();
    void loadChoices(source, request, control.signal).then(options => {
      if (!control.signal.aborted) setResult({ id, options });
    }).catch(reason => {
      if (!control.signal.aborted) setResult({ id, error: errorMessage(reason) });
    });
    return () => control.abort();
  }, [id, dynamic]);

  const resolved = result?.id === id ? result : undefined;
  const error = dynamic && resolved?.error;
  const loading = dynamic && ready && !resolved;
  const available = ready && !loading && !error;
  const raw = dynamic ? resolved?.options ?? [] : item.values ?? item.options ?? [];
  const options = raw.map(option => ({
    ...option, original: option.label, label: choiceLabel(item.key, option.label, dynamic ? option.label : pluginText(manifest, option.label)),
  }));
  const label = pluginText(manifest, item.label);
  const multi = item.type === 'multi';
  const selected = directory && value === '' && !multi && raw.some(row => row.value === '')
    ? [value] : selectedValues(item, value);
  const known = new Set<unknown>(options.map(option => option.value));
  // A lookup failure keeps explicit values pending. An unused default must
  // not prevent editing unrelated filters or reapplying local-only changes.
  const missing = available ? selected.filter(v => !known.has(v)) : input || implicit ? [] : selected;
  const valid = available ? !missing.length && (!directory || raw.length > 0) : !directory && (!!implicit || !selected.length);
  const verified = available && known.has(values[item.key]);
  useLayoutEffect(() => onValidity(item.key, revision, valid, verified), [item.key, revision, valid, verified, onValidity]);
  // An explicit empty value suppresses an obsolete, nonempty dynamic default.
  const cleared = dynamic && item.default != null && item.default !== '' ? '' : undefined;
  const invalid = missing.length > 0 && <div role="status" className="unavailable-options">
    <strong>{available ? t('已失效的选项') : label}</strong>
    {missing.map(v => <button key={JSON.stringify(v)} type="button" className="chip"
      onClick={() => onChange(multi ? selected.filter(other => other !== v) : cleared)}>
      {t('移除')} · {String(v)}
    </button>)}
  </div>;
  const term = directory?.search.trim().toLocaleLowerCase();
  const visible = !term ? options : options.filter(option => matchesChoice(option, term));
  return <div className={directory ? 'directory-choices' : 'source-choices'}>
    {directory ? <>
      {(available && options.length > 8 || directory.search) && <label>
        <span className="directory-lookup-label">
          {t('在{category}中搜索', { category: label })}
          {available && <span role="status" aria-atomic="true">{term ? visible.length + ' / ' : ''}{options.length}</span>}
        </span>
        <input type="search" aria-label={t('在{category}中搜索', { category: label })} autoComplete="off"
          value={directory.search} onChange={e => directory.setSearch(e.target.value)} />
      </label>}
      {invalid}
      {!available ? <p role="status">{loading ? t('正在加载选项') : !ready ? t('请先选择上级条件或输入关键词') : null}</p>
        : !visible.length ? <p role="status">{term ? t('没有结果') : t('暂无内容')}</p> : null}
      {available && <div className="directory-grid" role="group" aria-label={label}>
        {visible.map(option => {
          const active = selected.includes(option.value);
          return <button className={active ? 'chip active' : 'chip'} key={JSON.stringify(option.value)}
            type="button" disabled={directory.disabled} aria-pressed={active} data-choice={JSON.stringify(option.value)}
            onClick={() => onChange(!multi ? option.value : active ? selected.filter(v => v !== option.value)
              : [...selected, option.value], !multi)}>{option.label}</button>;
        })}
      </div>}
    </> : <>
      {invalid}
      {multi && available ?
        <MultiSourceFilter key={id} label={label} options={options} value={selected}
          onChange={onChange} /> :
        <label>{label}
          <select aria-label={(scope === 'feed' ? t('目录筛选：') : t('搜索筛选：')) + label}
            disabled={!available} value={available && selected.length ? JSON.stringify(selected[0]) : ''}
            onChange={e => onChange(options.find(option => JSON.stringify(option.value) === e.target.value)?.value ?? cleared)}>
            <option value="">{loading ? t('正在加载选项') : !ready ? t('请先选择上级条件或输入关键词') : t('不限制')}</option>
            {available && missing.length > 0 && <option disabled value={JSON.stringify(missing[0])}>{t('已失效的选项')} · {String(missing[0])}</option>}
            {options.map(option => <option key={JSON.stringify(option.value)} value={JSON.stringify(option.value)}>{option.label}</option>)}
          </select>
        </label>}
    </>}
    {error && <StatusMessage tone="danger" title={label + t('选项加载失败')}>
      {error}
      <button className="chip" type="button" onClick={() => setAttempt(v => v + 1)}>{t('重试')}</button>
    </StatusMessage>}
  </div>;
}

export function isChoice(item: SourceFilterDeclaration) {
  return Boolean(item.dynamic || item.type === 'multi' || item.type === 'select' || (!item.type && (item.values || item.options)));
}

// A nonempty default is not proof that a parent still offers it. Revoke the
// entire branch on the same render as an edit, before a child effect can run.
export function useOptionValidity(items: SourceFilterDeclaration[], values: Draft, keyword?: string) {
  type Check = { revision: string; valid: boolean; verified: boolean };
  const [checks, setChecks] = useState(() => new Map<string, Check>());
  const onValidity = useCallback<ChoiceProps['onValidity']>((key, revision, valid, verified) => {
    setChecks(previous => {
      const last = previous.get(key);
      if (last?.revision === revision && last.valid === valid && last.verified === verified) return previous;
      return new Map(previous).set(key, { revision, valid, verified });
    });
  }, []);
  const pending = new Set<string>();
  const revisions = new Map<string, string>();
  let invalid = false;
  for (const item of items) {
    const revision = JSON.stringify([values[item.key], item.dependsOn?.map(key => values[key]), item.keywordDependent && keyword]);
    revisions.set(item.key, revision);
    const check = checks.get(item.key);
    if (check?.revision !== revision || !check.verified) pending.add(item.key);
    if (check?.revision !== revision || !check.valid) invalid = true;
  }
  for (const parent of pending) {
    for (const item of items) if (item.dependsOn?.includes(parent)) pending.add(item.key);
  }
  const validation = (item: SourceFilterDeclaration) => ({
    blocked: Boolean(item.dependsOn?.some(parent => pending.has(parent))),
    revision: revisions.get(item.key)!,
    onValidity,
  });
  return { invalid, validation };
}

// Only an opaque key is written to history. Directory drafts stay in this tab and expire with its session.
type DirectoryFocus = { value?: string; index: number; top: number };
const drafts = new Map<string, { values: Draft; search: string; focus?: DirectoryFocus }>();
for (const event of ['hp:session-rotated', 'hp:unauthorized', 'hp:app-locked', 'hp:browse-invalidated']) {
  window.addEventListener(event, () => drafts.clear());
}

export function SourceDirectory({ source, manifest, feed, initial, open }: {
  source: string;
  manifest: Record<string, unknown>;
  feed: DirectoryFeed;
  initial: Draft;
  open: (values: Draft) => void;
}) {
  const { item, parents } = directoryFields(feed)!;
  const [initialDraft] = useState(() => drafts.get(history.state?.hpDirectory));
  const [values, setValues] = useState(initialDraft?.values ?? initial);
  const [search, setSearch] = useState(initialDraft?.search ?? '');
  const selected = values[item.key] ?? item.default;
  const lastOption = useRef(initialDraft?.focus);
  useEffect(() => {
    if (!initialDraft) return;
    const grid = document.querySelector('.site-directory');
    if (!grid) return;
    let frame: number | undefined;
    const stop = () => {
      if (frame !== undefined) cancelAnimationFrame(frame);
      observer.disconnect();
      stopListening();
    };
    const restore = () => {
      frame = undefined;
      if (document.activeElement !== document.body && document.activeElement?.id !== 'page-content') return stop();
      const entries = Array.from(grid.querySelectorAll<HTMLButtonElement>('.directory-grid button'));
      const saved = initialDraft.focus;
      // A directory draft can also come from an empty lookup or an unsubmitted group.
      if (saved && !grid.querySelector('.directory-grid')) return;
      const anchor = saved && (entries.find(button => button.dataset.choice === saved.value)
        ?? entries[Math.min(saved.index, entries.length - 1)]);
      const target = anchor ?? grid.querySelector<HTMLInputElement>('.directory-choices input')
        ?? grid.querySelector<HTMLButtonElement>('.directory-actions button') ?? entries[0];
      if (!target || target.disabled) return;
      stop();
      focusBrowseAnchor(target);
      const bounds = target.getBoundingClientRect();
      const bar = grid.querySelector('.directory-actions')?.getBoundingClientRect();
      if (anchor && saved && saved.top >= 0 && saved.top + bounds.height <= Math.min(innerHeight, bar?.top ?? innerHeight)) {
        window.scrollBy(0, bounds.top - saved.top);
      } else target.scrollIntoView({ block: 'nearest' });
    };
    const schedule = () => { frame ??= requestAnimationFrame(restore); };
    const observer = new MutationObserver(schedule);
    const stopListening = onScrollIntent(stop);
    observer.observe(grid, { childList: true, attributes: true, attributeFilter: ['disabled'], subtree: true });
    schedule();
    return stop;
  }, []);
  const multi = item.type === 'multi';
  const effective = Object.fromEntries((feed.options ?? []).map(o => [o.key, values[o.key] ?? o.default]));
  const { invalid, validation } = useOptionValidity([...parents, item], effective);
  const leaf = validation(item);
  // A trip to site search can happen before the user opens a category.
  // Preserve that draft in memory too. Never put the lookup term in the URL.
  const rememberDraft = (next: Draft, term: string) => {
    const existing = history.state?.hpDirectory;
    const key = existing ?? crypto.getRandomValues(new Uint32Array(4)).join('-');
    if (!existing) history.replaceState({ ...history.state, hpDirectory: key }, '');
    drafts.set(key, { values: next, search: term, focus: lastOption.current });
    if (drafts.size > 32) drafts.delete(drafts.keys().next().value!);
  };
  const lookup = (term: string) => {
    // Clearing or shortening the lookup keeps the last picked option visible.
    // Only a new search can hide it and should return focus to the field.
    if (!search.includes(term)) lastOption.current = undefined;
    setSearch(term);
    rememberDraft(values, term);
  };
  const update = (field: SourceFilterDeclaration, value: unknown) => {
    const next = resetDependents({ ...values }, feed.options ?? [], field.key);
    if (value === undefined) delete next[field.key];
    else next[field.key] = value;
    if (field.key !== item.key) {
      lastOption.current = undefined;
      setSearch('');
    }
    setValues(next);
    rememberDraft(next, field.key === item.key ? search : '');
    return next;
  };
  const enter = (next: Draft) => {
    rememberDraft(next, search);
    open(next);
  };
  const common = { source, manifest, scope: 'feed' as const, feed: feed.key, values: effective };
  return <section className="site-directory" aria-label={pluginText(manifest, item.label)}
    onClickCapture={event => {
      const option = (event.target as Element).closest<HTMLButtonElement>('[data-choice]');
      if (!option) return;
      lastOption.current = {
        value: option.dataset.choice, top: option.getBoundingClientRect().top,
        index: Array.from(event.currentTarget.querySelectorAll('[data-choice]')).indexOf(option),
      };
    }}>
    {pluginText(manifest, feed.label) !== pluginText(manifest, item.label) && <h2>{pluginText(manifest, item.label)}</h2>}
    {parents.length > 0 && <div className="action-row">
      {parents.map(parent => <SourceChoices key={parent.key} {...common} {...validation(parent)} item={parent}
        value={effective[parent.key]} onChange={value => update(parent, value)} />)}
    </div>}
    <SourceChoices {...common} {...leaf} item={item} value={selected}
      directory={{ search, setSearch: lookup, disabled: leaf.blocked }}
      onChange={(value, openSelection) => {
        const next = update(item, value);
        if (openSelection && !leaf.blocked) open(next);
      }} />
    {multi && <div className="action-row directory-actions">
      <button type="button" className="primary-link" disabled={invalid}
        onClick={() => enter({ ...values, [item.key]: selectedValues(item, selected) })}>{t('查看结果')} · {selectedValues(item, selected).length || t('全部')}</button>
      <button type="button" className="chip" disabled={!selectedValues(item, selected).length} onClick={() => { lastOption.current = undefined; update(item, []); }}>{t('清除本组')}</button>
    </div>}
  </section>;
}
