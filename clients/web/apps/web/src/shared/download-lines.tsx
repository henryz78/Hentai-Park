import { useEffect, useState } from 'react';
import { AdaptiveSheet } from '@hentai-park/design-system';
import { api } from '../api.js';
import { t } from '../i18n.js';
import { useBackDismissable } from '../native.js';
import { errorMessage } from '../page-ui.js';

type Chapter = { chapterId: string; title: string };
type Line = Awaited<ReturnType<typeof api.downloadLines>>['items'][number];

export function lineTitle(line: Line) {
  return [line.label, line.quality && !line.label.includes(String(line.quality)) ? line.quality + 'p' : '',
    line.format?.toUpperCase()].filter(Boolean).join(' · ');
}

function EpisodeLines({ source, workId, chapter, automatic, set, choice }: {
  source: string; workId: string; chapter: Chapter; automatic: boolean;
  set: (value: string) => void; choice: string;
}) {
  const [lines, setLines] = useState<Line[]>();
  const [error, setError] = useState('');
  const [attempt, load] = useState(automatic ? 1 : 0);
  useEffect(() => {
    if (!attempt) return;
    const controller = new AbortController();
    setError('');
    void api.downloadLines({source, workId, chapterId: chapter.chapterId}, controller.signal).then(result => {
      if (!controller.signal.aborted) setLines(result.items);
    }).catch(reason => {
      if (!controller.signal.aborted) setError(errorMessage(reason));
    });
    return () => controller.abort();
  }, [source, workId, chapter.chapterId, attempt]);
  return <div className="download-line-row">
    <label>{chapter.title}
      <select value={choice} onChange={event => set(event.target.value)}>
        <option value="">{t('自动选择可下载的线路')}</option>
        {lines?.map(line => <option key={line.key} value={line.key}>{lineTitle(line)}</option>)}
      </select>
    </label>
    {!attempt || error || lines?.length === 0 ?
      <button type="button" className="chip" onClick={() => load(n => n + 1)}>
        {t(attempt ? '重新加载线路' : '线路与清晰度')}
      </button> : !lines && <span role="status">{t('正在读取播放线路')}</span>}
    {(error || lines?.length === 0) && <span role="status">{error || t('暂无内容')} · {t('自动选择可下载的线路')}</span>}
  </div>;
}

export function DownloadLines({ source, workId, chapters, cancel, confirm }: {
  source: string; workId: string; chapters: Chapter[]; cancel: () => void;
  confirm: (choices: Map<string, string>) => void;
}) {
  const [choices, update] = useState(new Map<string, string>());
  useBackDismissable(true, cancel);
  return <AdaptiveSheet open title={t('下载线路')} closeLabel={t('取消')} onClose={cancel}>
    <p>{t('可按集选择线路。未指定时自动选择，已有任务保持原线路。')}</p>
    {chapters.map(chapter => <EpisodeLines key={chapter.chapterId}
      source={source} workId={workId} chapter={chapter} automatic={chapters.length === 1}
      set={value => update(prior => new Map(prior).set(chapter.chapterId, value))}
      choice={choices.get(chapter.chapterId) ?? ''} />)}
    <div className="action-row">
      <button type="button" className="chip" onClick={cancel}>{t('取消')}</button>
      <button type="button" className="primary-link" disabled={!chapters.length} onClick={() => confirm(choices)}>
        {t('下载')} · {chapters.length}
      </button>
    </div>
  </AdaptiveSheet>;
}
