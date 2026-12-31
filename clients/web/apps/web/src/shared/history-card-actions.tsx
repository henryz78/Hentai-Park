import { useContext, useEffect, useRef, useState } from 'react';
import { TabChangesContext } from './tab-changes.js';
import { api, type ApiWork } from '../api.js';
import { SourceCatalog } from '../app/app-context.js';
import { InteractionPanel } from '../content-controls.js';
import { t } from '../i18n.js';
import { errorMessage } from '../page-ui.js';

function blockableAuthors(item: ApiWork) {
  const names = [
    ...(item.authors ?? []).map(author => typeof author === 'string' ? author : author.name ?? author.label),
    ...(item.tags ?? []).filter(tag => ['artist', 'author', 'group'].includes(tag.namespace ?? '')).map(tag => tag.label),
  ];
  return [...new Set(names.map(name => name?.trim()).filter((name): name is string => Boolean(name)))];
}

export function HistoryCardActions({ work, onChanged, detail = false }: { work: ApiWork; onChanged: () => void; detail?: boolean }) {
  const { blocks } = useContext(TabChangesContext);
  const source = useContext(SourceCatalog).data?.find(item => item.source === work.source);
  const capabilities = source?.manifest?.capabilities as Record<string, unknown> | undefined;
  const [interaction, setInteraction] = useState(false);
  const [authors, setAuthors] = useState<string[]>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const lookup = useRef<AbortController | null>(null);
  const authorButton = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    setAuthors(undefined);
    setError('');
    setBusy(false);
    return () => lookup.current?.abort();
  }, [blocks]);

  async function chooseAuthor() {
    setBusy(true);
    setError('');
    const controller = new AbortController();
    lookup.current = controller;
    try {
      const item = detail ? work : await api.work(work.source, work.workId, controller.signal);
      if (controller.signal.aborted || !blocks.active) return;
      const choices = blockableAuthors(item);
      if (choices.length) setAuthors(choices);
      else setError(t('本站未提供作者信息'));
    } catch (reason) {
      if (!controller.signal.aborted) setError(errorMessage(reason));
    } finally {
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  async function block(author?: string) {
    setBusy(true);
    setError('');
    try {
      await blocks.block(work, author);
      if (blocks.active) onChanged();
    } catch (reason) {
      if (blocks.active) setError(errorMessage(reason));
    } finally {
      if (blocks.active) setBusy(false);
    }
  }

  return <>
    <div className="action-row">
      <button className="chip" disabled={busy} onClick={() => void block()}>{t('屏蔽作品')}</button>
      {(!detail || blockableAuthors(work).length > 0) && <button ref={authorButton} className="chip" disabled={busy} aria-expanded={Boolean(authors)} onClick={() => void chooseAuthor()}>{t('屏蔽作者')}</button>}
    </div>
    {authors && <fieldset><legend>{t('屏蔽作者')}</legend>
      <div className="action-row">
        {authors.map(author => <button key={author} className="chip" disabled={busy} onClick={() => void block(author)}>{author}</button>)}
        <button className="chip" disabled={busy} onClick={() => { setAuthors(undefined); authorButton.current?.focus(); }}>{t('取消')}</button>
      </div>
    </fieldset>}
    {work.interactionAvailable !== false && (detail ? work.capabilities.interaction : source?.enabled && capabilities?.interaction === true) && <details onToggle={event => setInteraction(event.currentTarget.open)}>
      <summary>{t('原站互动')}</summary>
      {interaction && <InteractionPanel source={work.source} workId={work.workId} title={work.title} />}
    </details>}
    {error && <p role="alert">{error}</p>}
  </>;
}
