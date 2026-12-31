import { historyScopeKey, type HistoryEntry } from '../api.js';
import { t } from '../i18n.js';

export function HistoryRemovalDetails({ entries }: { entries: readonly HistoryEntry[] }) {
  return (
    <>
      {t('已选 {value0}', { value0: entries.length })} · {t('收藏、已读状态和下载文件都会保留。')}
      <ul className="history-removal-details">
        {entries.map(entry => (
          <li key={historyScopeKey(entry)}>
            <strong dir="auto">{entry.workTitle || entry.workId}</strong>
            <div>
              <bdi>{entry.source}</bdi>
              {entry.workTitle && entry.workTitle !== entry.workId ? <> · <bdi>#{entry.workId}</bdi></> : null}
              {entry.chapterTitle ? <> · <bdi>{entry.chapterTitle}</bdi></> : null}
              {entry.chapterId && entry.chapterId !== entry.chapterTitle ? <> · <bdi>#{entry.chapterId}</bdi></> : null}
            </div>
          </li>
        ))}
      </ul>
    </>
  );
}
