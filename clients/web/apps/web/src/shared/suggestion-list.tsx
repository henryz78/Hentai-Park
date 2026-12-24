import { useContext } from 'react';
import type { SearchSuggestion } from '../api.js';
import { SourceNames } from '../app/app-context.js';

type Props = {
  items: (SearchSuggestion & {source?: string})[];
  choose: (keyword: string, source?: string) => void;
};

export function SuggestionList({items, choose}: Props) {
  const names = useContext(SourceNames);
  return (
    <section>
      {items.map(item => {
        const subtitle = [
          item.source && (names[item.source] ?? item.source),
          item.subtitle !== item.label && item.subtitle,
        ].filter(Boolean).join(' · ');
        return (
          <button
            key={JSON.stringify([item.source, item.keyword])}
            type="button"
            className="search-suggestion-item"
            onMouseDown={event => event.preventDefault()}
            onClick={() => choose(item.keyword, item.source)}
          >
            <strong>{item.label}</strong>
            {subtitle && <small className="muted">{subtitle}</small>}
          </button>
        );
      })}
    </section>
  );
}
