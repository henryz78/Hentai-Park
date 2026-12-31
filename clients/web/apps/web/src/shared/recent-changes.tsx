import { useRef, useState, useSyncExternalStore } from 'react';
import { showToast } from '@hentai-park/design-system';
import { ApiError } from '../api.js';
import { t } from '../i18n.js';
import { errorMessage } from '../page-ui.js';

interface RecentRow { title: string; source: string; key: string }

// This store is owned by one signed-in tab. Only the short-lived toast is available in private mode.
export class RecentChanges<Change extends RecentRow> {
  active = false;
  private rows: Change[] = [];
  private listeners = new Set<() => void>();
  constructor(private readonly enabled: boolean) {}
  snapshot = () => this.rows;
  subscribe = (notify: () => void) => {
    this.listeners.add(notify);
    return () => { this.listeners.delete(notify); };
  };

  protected update(rows: Change[]) {
    this.rows = rows;
    this.listeners.forEach(notify => notify());
  }

  remember(change: Change) {
    if (!this.active || !this.enabled) return;
    this.update([change, ...this.rows.filter(row => row.key !== change.key)].slice(0, 8));
  }

  forget(key: string) {
    if (this.rows.some(row => row.key === key)) this.update(this.rows.filter(row => row.key !== key));
  }
}

export function RecentChangesPanel<Change extends RecentRow>({ changes, title, className, label, undoRow, hint, disabled = false }: {
  changes: RecentChanges<Change>;
  title: string;
  className: string;
  label: (row: Change) => string;
  undoRow: (row: Change) => Promise<string>;
  disabled?: boolean;
  hint?: string;
}) {
  const rows = useSyncExternalStore(changes.subscribe, changes.snapshot);
  const [busy, setBusy] = useState(false);
  const summary = useRef<HTMLElement>(null);
  if (!rows.length) return null;

  async function undo(row: Change, trigger: HTMLButtonElement) {
    if (disabled || busy || !changes.snapshot().includes(row)) return;
    setBusy(true);
    try {
      const message = await undoRow(row);
      if (changes.active) showToast(message, 'success');
    } catch (reason) {
      if (changes.active) showToast(reason instanceof ApiError && reason.status === 409
        ? t('内容已发生变化，请刷新后重试。') : errorMessage(reason), 'danger');
    } finally {
      setBusy(false);
      if (changes.active && !changes.snapshot().includes(row) &&
          (document.activeElement === trigger || !trigger.isConnected && document.activeElement === document.body)) {
        (changes.snapshot().length ? summary.current : document.getElementById('page-content'))?.focus({ preventScroll: true });
      }
    }
  }

  return <details className={'recent-changes ' + className}>
    <summary ref={summary}>{title} · {rows.length}</summary>
    <p className="muted">{t('这里最多保留 8 项。刷新页面、锁定或切换无痕模式会清空记录。')}</p>
    {hint && <p role="status">{hint}</p>}
    <ul aria-busy={busy}>
      {rows.map(row => {
        const description = label(row);
        return <li key={row.key}>
          <div><strong><bdi>{row.title}</bdi></strong><small>{description} · <bdi>{row.source}</bdi></small></div>
          <button type="button" className="chip" disabled={disabled} aria-disabled={busy || disabled} onClick={event => void undo(row, event.currentTarget)}
            aria-label={[t('撤销'), description, row.title, row.source].join(' · ')}>{t('撤销')}</button>
        </li>;
      })}
    </ul>
  </details>;
}
