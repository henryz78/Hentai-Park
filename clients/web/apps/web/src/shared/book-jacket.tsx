import type { ApiWork } from '../api.js';
import { DiscoveryTitle, isRemoteSource, useContentDisplay } from '../discovery-translation.js';
import './book-jacket.css';

export function workAuthors(work: ApiWork) {
  return Array.isArray(work.authors)
    ? work.authors.map(a => typeof a === 'string' ? a : a?.name ?? a?.label ?? '').filter(Boolean).join(' · ')
    : '';
}

// UTF-8 FNV-1a. Use the same source/work identity and paper order on every platform.
function paperIndex(work: ApiWork) {
  let hash = 2166136261;
  for (const byte of new TextEncoder().encode(work.source + '/' + work.workId)) {
    hash = Math.imul(hash ^ byte, 16777619);
  }
  return (hash >>> 0) % 6;
}

export function BookJacket({work}: {work: ApiWork}) {
  const author = workAuthors(work);
  const authorParts = author.split(/(?<=[a-z])(?=[A-Z])/);
  // Let long handles wrap evenly when they have no natural break point.
  if (authorParts.length === 1 && /^[a-zA-Z0-9_]{14,}$/.test(author)) {
    const middle = Math.ceil(author.length / 2);
    authorParts.splice(0, 1, author.slice(0, middle), author.slice(middle));
  }
  const translation = useContentDisplay();
  const remote = isRemoteSource(work.source);
  const parts = (!remote || !translation.enabled) && /^(【.+?】)([（(].+[)）])$/u.exec(work.title);
  return (
    <div className="book-jacket" data-paper={paperIndex(work)}>
      <h3 dir="auto">
        {parts ? <>{parts[1]}<span className="book-volume">{parts[2]}</span></> : remote ? <DiscoveryTitle text={work.title} /> : work.title}
      </h3>
      {author && (
        <span dir="auto" title={author}>
          {authorParts.map((part, i) => <span key={i}>{i > 0 && <wbr />}{part}</span>)}
        </span>
      )}
    </div>
  );
}
