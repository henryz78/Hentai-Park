import { useEffect, useState } from 'react';
import { api } from '../api.js';

export type SourceFilterDeclaration = {
  key: string;
  label: string;
  type: string;
  secret?: boolean;
  step?: number;
  min?: number;
  max?: number;
  dynamic?: boolean;
  dependsOn?: string[];
  keywordDependent?: boolean;
  default?: unknown;
  values?: Array<{ value: string | number | boolean; label: string; albumAvailable?: boolean }>;
  options?: Array<{ value: string | number | boolean; label: string }>;
};

export type DirectoryFeed = {
  key: string;
  label: string;
  albumAvailable?: boolean;
  options?: SourceFilterDeclaration[];
  commonFilters?: Record<string, { range?: true | string[]; sort?: true | string[] }>;
  directory?: { option: string; mode: 'page' | 'shortcut' };
};

export type Choices = NonNullable<SourceFilterDeclaration['values']>;
export type Draft = Record<string, unknown>;

export function directoryFields(feed?: DirectoryFeed) {
  const options = feed?.options ?? [];
  if (feed?.directory?.mode !== 'page' && feed?.directory?.mode !== 'shortcut') return;
  const item = options.find(option => option.key === feed.directory?.option);
  if (!item || !['select', 'multi'].includes(item.type ?? 'select')) return;
  const keys = new Set([item.key]);
  for (const key of keys) {
    for (const parent of options.find(o => o.key === key)?.dependsOn ?? []) keys.add(parent);
  }
  return { item, keys, parents: options.filter(option => keys.has(option.key) && option !== item) };
}

export function parseFilters(text?: string) {
  try {
    const fields = JSON.parse(text || '{}');
    if (fields && typeof fields === 'object' && !Array.isArray(fields)) return fields as Draft;
  } catch { /* The feed request will report malformed parameters. */ }
  return {};
}

// An empty multi selection can identify the 'all' page in a directory. Retain it in
// the URL, but never persist navigation state or sensitive fields as preferences.
export function filterPreset(params: URLSearchParams, options: SourceFilterDeclaration[], excluded?: Set<string>) {
  const allowed = new Set(options.filter(o => !o.secret && o.type !== 'password' && !excluded?.has(o.key)).map(o => o.key));
  const fields = Object.entries(parseFilters(params.get('filters') ?? '')).filter(([key]) => key === 'common' || allowed.has(key));
  const result = new URLSearchParams();
  if (fields.length) result.set('filters', JSON.stringify(Object.fromEntries(fields)));
  for (const key of ['from', 'to']) if (params.get(key)) result.set(key, params.get(key)!);
  return result;
}

export function activeFilterCount(values: Draft, options: SourceFilterDeclaration[], excluded?: Set<string>) {
  return Object.entries(values).filter(([key, value]) =>
    !excluded?.has(key) && value !== '' && value != null && !(Array.isArray(value) && !value.length)
    && JSON.stringify(value) !== JSON.stringify(options.find(o => o.key === key)?.default),
  ).length;
}

export function selectedValues(item: SourceFilterDeclaration, value: unknown): unknown[] {
  if (value === undefined || (item.dynamic && value === '')) return [];
  return item.type === 'multi' && Array.isArray(value) ? value : [value];
}

export function choiceRequest(item: SourceFilterDeclaration, values: Draft, feed?: string, keyword?: string) {
  const parents = Object.fromEntries((item.dependsOn ?? []).map(key => [key, values[key]]));
  const ready = Object.values(parents).every(val =>
    typeof val === 'boolean' || (typeof val === 'number' && Number.isFinite(val)) || (typeof val === 'string' && Boolean(val)),
  );
  if (!ready || (item.keywordDependent && !keyword?.trim())) return;
  return {
    filter: item.key, values: parents,
    ...(feed !== undefined ? { scope: 'feed', feed } : { scope: 'search', keyword: item.keywordDependent ? keyword : '' }),
  };
}

// 进分类前要核对选项。目录刚读过的选项直接复用，不再为核对多读一次站点。
const loadedChoices = new Map<string, { time: number; items: Choices }>();
const choicesId = (source: string, body: object) => JSON.stringify([source, body]);
if (typeof window !== 'undefined') {
  for (const event of ['hp:session-rotated', 'hp:unauthorized', 'hp:app-locked', 'hp:browse-invalidated']) {
    window.addEventListener(event, () => loadedChoices.clear());
  }
}

export async function loadChoices(source: string, body: Record<string, unknown>, signal: AbortSignal): Promise<Choices> {
  const { items } = await api.sourceFilterOptions(source, body, signal);
  if (signal.aborted) return items;
  const id = choicesId(source, body);
  loadedChoices.delete(id);
  loadedChoices.set(id, { time: Date.now(), items });
  if (loadedChoices.size > 64) loadedChoices.delete(loadedChoices.keys().next().value!);
  return items;
}

type Check = { key: string; failed: boolean };

// URL parameters and restored presets can bypass the editor. Validate the original,
// typed values in dependency order before starting the first content request.
async function checkChoices(source: string, options: SourceFilterDeclaration[], values: Draft,
  verified: Map<string, Choices>, signal: AbortSignal, feed?: string, keyword?: string): Promise<Check | undefined> {
  const pending = new Set(options.filter(o => (o.dynamic || ['select', 'multi'].includes(o.type ?? 'select'))
    && selectedValues(o, values[o.key]).length).map(o => o.key));
  const effective = Object.fromEntries(options.map(o => [o.key, values[o.key] ?? o.default]));
  for (const key of pending) {
    const item = options.find(o => o.key === key);
    for (const parent of item?.dependsOn ?? []) {
      if (options.some(o => o.key === parent && (o.dynamic || (o.type ?? 'select') === 'select'))) pending.add(parent);
    }
  }
  while (pending.size) {
    if (signal.aborted) return;
    const item = options.find(o => pending.has(o.key) && !o.dependsOn?.some(key => pending.has(key)));
    if (!item) return { key: pending.values().next().value!, failed: false };
    const key = item.key;
    pending.delete(key);
    let choices = item.values ?? item.options ?? [];
    const accepts = () => {
      const known = new Set<unknown>(choices.map(o => o.value));
      return selectedValues(item, effective[key]).every(value => known.has(value));
    };
    if (item.dynamic) {
      const request = choiceRequest(item, effective, feed, keyword);
      if (!request) return { key, failed: false };
      const recent = loadedChoices.get(choicesId(source, request));
      if (recent && Date.now() - recent.time < 5 * 60 * 1000) choices = recent.items;
      // 缓存里没有选中的值时重新读取，避免把新出现的分类误判为失效。
      if (!recent || choices !== recent.items || !accepts()) {
        try {
          choices = await loadChoices(source, request, signal);
        } catch {
          return { key, failed: true };
        }
      }
    }
    verified.set(item.key, choices);
    if (!accepts()) return { key, failed: false };
  }
}

export function useVerifiedFilters({ enabled, source, options, values, feed, keyword, version }: {
  enabled: boolean; source: string; options: SourceFilterDeclaration[]; values: Draft;
  feed?: string; keyword?: string; version?: unknown;
}) {
  const [attempt, change] = useState(0);
  const [result, setResult] = useState<{ id: string; issue?: Check; verified: Map<string, Choices> }>();
  const needsCheck = enabled && options.some(o => selectedValues(o, values[o.key]).length
    && (o.dynamic || ['select', 'multi'].includes(o.type ?? 'select')));
  const id = needsCheck ? JSON.stringify([source, feed, keyword, values, version, attempt]) : '';
  useEffect(() => {
    if (!id) return;
    const controller = new AbortController();
    const verified = new Map<string, Choices>();
    void checkChoices(source, options, values, verified, controller.signal, feed, keyword).then(issue => {
      if (!controller.signal.aborted) setResult({ id, issue, verified });
    });
    return () => controller.abort();
  }, [id]);
  const checking = needsCheck && result?.id !== id;
  const issue = needsCheck && result?.id === id ? result.issue : undefined;
  const verified = needsCheck && result?.id === id ? result.verified : undefined;
  return { ready: !checking && !issue, checking, issue, verified, retry: () => change(value => value + 1) };
}
