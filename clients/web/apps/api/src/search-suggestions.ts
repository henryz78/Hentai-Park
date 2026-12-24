import type { DatabaseSync } from 'node:sqlite';
import { isSourceKey } from '@hentai-park/source-contract';
import type { SourceCatalog } from './catalog.js';
import { contentError, contentObject, contentText } from './content-model.js';
import type { DictionaryTerm, WebDaemon } from './daemon.js';

type Item = {keyword: string; label: string; subtitle?: string};

function selection(input?: string): string[] | undefined {
  if (input === undefined) return undefined;
  try {
    const sources: unknown = JSON.parse(input);
    if (Array.isArray(sources) && sources.length <= 1024 && sources.every(value => isSourceKey(value))) return sources;
  } catch { /* Invalid filters must never widen the search. */ }
  throw contentError('BAD_REQUEST', 400);
}

// Retain the user's other terms and any explicit syntax. Only a plugin can introduce site-specific syntax.
function localItems(query: string, dictionary: DictionaryTerm[]): Item[] {
  const last = /(?:^|\s)-?(?:[a-z]+:)?(?:"([^"]*)"?\$?|([^\s"]*))$/id.exec(query);
  const range = last?.indices?.[1] ?? last?.indices?.[2];
  const before = range ? query.slice(0, range[0]) : '';
  const after = range ? query.slice(range[1]) : '';
  return dictionary.flatMap(({name, namespace, translation}) => {
    const keyword = before + name + after;
    if (!name || keyword.length > 512) return [];
    return [{keyword, label: translation, subtitle: namespace ? namespace + ':' + name : name}];
  });
}

function merge(remote: Item[], local: Item[]) {
  const seen = new Set<string>();
  const items: Item[] = [];
  for (const item of [...remote, ...local]) {
    const key = item.keyword.toLowerCase();
    if (seen.has(key)) continue;
    items.push(item);
    seen.add(key);
    if (items.length === 20) break;
  }
  return {items};
}

export class SearchSuggestions {
  constructor(
    private readonly db: DatabaseSync,
    private readonly catalog: SourceCatalog,
    private readonly daemon: Pick<WebDaemon, 'dictionary'>,
  ) {}

  private permitted(source?: string) {
    // Tabs and in-flight dictionary reads may predate a change to privacy or source selection.
    return Boolean(this.db.prepare(`SELECT 1 FROM app_settings
      WHERE key='onlineSearchSuggestions' AND value_json='true'
      AND NOT EXISTS (SELECT 1 FROM app_settings WHERE key='incognito' AND value_json='true')
      AND NOT EXISTS (SELECT 1 FROM app_settings s, json_each(s.value_json) e
        WHERE s.key='aggregateExcluded' AND e.value=?)`).get(source ?? null));
  }

  private async dictionary(keyword: string, sources: string[], single: boolean, signal?: AbortSignal) {
    try {
      return await this.daemon.dictionary(keyword, sources, single, signal);
    } catch {
      signal?.throwIfAborted();
      return [];
    }
  }

  automaticScope(source?: string, sources?: string, category?: string) {
    const included = source ? [source] : this.catalog.suggestionSources(selection(sources), category).map(site => site.source);
    const eligible = new Set(included);
    return (site: string) => eligible.has(site) && this.permitted(source ? undefined : site);
  }

  async aggregate(keyword: string, sources?: string, category?: string, signal?: AbortSignal) {
    if (!keyword.trim()) return {items: [], sources: []};
    const sites = this.catalog.suggestionSources(selection(sources), category);
    const dictionary = await this.dictionary(keyword, sites.map(site => site.source), false, signal);
    signal?.throwIfAborted();
    return {
      ...merge([], localItems(keyword, dictionary)),
      sources: this.permitted() ? sites.filter(site => site.online).map(site => site.source) : [],
    };
  }

  async single(source: string, keyword: string, aggregate: boolean, signal?: AbortSignal) {
    const manifest = this.catalog.manifest(source);
    if (aggregate && !this.permitted(source)) return {items: []};
    const dictionary = await this.dictionary(keyword, [source], true, signal);
    signal?.throwIfAborted();
    const local = localItems(keyword, dictionary);
    if (!this.permitted(aggregate ? source : undefined) || !manifest.capabilities?.searchSuggestions) {
      return merge([], aggregate ? [] : local);
    }
    try {
      const raw = await this.catalog.invoke(source, 'searchSuggestions', {keyword, dictionary}, signal);
      signal?.throwIfAborted();
      if (!Array.isArray(raw) || raw.length > 100) throw contentError('PARSE');
      const remote = raw.map(value => {
        const row = typeof value === 'string' ? {keyword: value, label: value} : contentObject(value);
        const word = contentText(row.keyword ?? row.label, 512);
        return {
          keyword: word,
          label: contentText(row.label ?? word, 512),
          subtitle: row.subtitle === undefined ? '' : contentText(row.subtitle, 1024, true),
        };
      });
      return merge(remote, local);
    } catch (error) {
      signal?.throwIfAborted();
      if (!local.length) throw error;
      return merge([], local);
    }
  }
}
