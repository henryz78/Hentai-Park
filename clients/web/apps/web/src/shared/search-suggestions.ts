import { useEffect, useState } from 'react';
import { api, type SearchSuggestion } from '../api.js';

type Item = SearchSuggestion & { source?: string };
type Resolved = Awaited<ReturnType<typeof api.resolveSearch>>['items'];
type Batch = { key: string; suggestions: Item[]; resolved: Resolved };

function looksResolvable(input: string): boolean {
  const trimmed = input.trim();
  if (!trimmed) return false;
  return (
    /^https?:\/\//i.test(trimmed) ||
    /^(?:RJ|BJ|VJ)\d{5,10}$/i.test(trimmed) ||
    /^[A-Z]{2,6}-\d{2,6}$/i.test(trimmed) ||
    /^d_\d{5,10}$/i.test(trimmed) ||
    /^\d{5,9}$/.test(trimmed)
  );
}

// Interleave in source order to keep a slow or very prolific site from monopolizing the menu.
function combine(groups: Item[][]) {
  const result: Item[] = [];
  for (let i = 0; i < 20; ++i) {
    for (const group of groups) {
      if (group[i]) result.push(group[i]);
      if (result.length === 12) return result;
    }
  }
  return result;
}

type Options = {
  term: string;
  source: string;
  sources?: string;
  category?: string;
  excluded: string;
  resolve?: boolean;
};

export function useSearchSuggestions({term, source, sources, category, excluded, resolve = true}: Options) {
  const key = JSON.stringify([term, source, sources, category, excluded]);
  const [batch, setBatch] = useState<Batch>();
  useEffect(() => {
    if (!term) {
      setBatch(undefined);
      return;
    }
    const controller = new AbortController();
    const {signal} = controller;
    const groups: Item[][] = [];
    let resolved: Resolved = [];
    const publish = () => {
      if (!signal.aborted) setBatch({key, suggestions: combine(groups), resolved});
    };
    const fetchSuggestions = async () => {
      const initial = await api.suggestions(term, source || undefined, signal, {sources, category});
      if (signal.aborted) return;
      groups.push(initial.items);
      publish();
      if (source || !initial.sources?.length) return;
      const pending = initial.sources.entries();
      const worker = async () => {
        for (const [index, site] of pending) {
          if (signal.aborted) return;
          try {
            const result = await api.suggestions(term, site, signal, {aggregate: 'true'});
            if (signal.aborted) return;
            groups[index + 1] = result.items.map(item => ({...item, source: site}));
            publish();
          } catch {
            // Each source is independent. Local matches and completed sites stay available.
          }
        }
      };
      groups.push(...initial.sources.map(() => []));
      await Promise.all(Array.from({length: Math.min(4, initial.sources.length)}, worker));
    };
    const timer = setTimeout(() => {
      void fetchSuggestions().catch(() => {});
      if (resolve && looksResolvable(term)) {
        void api.resolveSearch(term, source || undefined, signal, {sources, category}).then(result => {
          resolved = result.items.slice(0, 4);
          publish();
        }).catch(() => {});
      }
    }, 300);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [key, term, source, sources, category, resolve]);
  return batch?.key === key ? batch : {suggestions: [], resolved: []};
}
