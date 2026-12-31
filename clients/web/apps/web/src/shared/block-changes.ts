import { showToast, type ToastAction } from '@hentai-park/design-system';
import { api, ApiError, type ApiWork } from '../api.js';
import { t } from '../i18n.js';
import { errorMessage } from '../page-ui.js';
import { RecentChanges } from './recent-changes.js';

type Rule = 'blockedWorks' | 'blockedAuthors';
type Snapshot = Awaited<ReturnType<typeof api.settings>>;
type Saved = (previous: number, result: Snapshot) => void;

function list({ settings }: Snapshot, rule: Rule): string[] {
  const entries = settings[rule];
  if (entries == null) return [];
  if (!Array.isArray(entries) || !entries.every(value => typeof value === 'string')) throw conflict();
  return entries;
}

const conflict = () => new Error(t('设置已更改，请重新检查屏蔽规则。'));

class BlockUndo implements ToastAction {
  constructor(
    private readonly changes: BlockChanges,
    readonly start: number,
    readonly rule: Rule,
    readonly value: string,
    readonly source: string,
    readonly title: string,
  ) {}
  get key() { return this.rule + ':' + this.value; }
  get replaceKey() { return this.key; }
  get actionLabel() { return t('撤销'); }
  get label() { return t(this.rule === 'blockedAuthors' ? '已屏蔽作者' : '已屏蔽作品'); }
  onExpire = () => this.changes.remember(this);
  onAction = () => this.changes.undo([this]);
  get batch() {
    return {
      key: this.rule + ':' + this.start,
      message: (count: number) => t(this.rule === 'blockedAuthors' ? '已屏蔽 {count} 位作者' : '已屏蔽 {count} 部作品', { count }),
      label: (count: number) => t('撤销这 {count} 项', { count }),
      failure: (_: number, reason: unknown) => errorMessage(reason),
      perform: async (actions: ToastAction[]) => {
        const rows = actions.map(action => {
          if (!(action instanceof BlockUndo) || action.changes !== this.changes || action.rule !== this.rule ||
              action.start !== this.start) throw conflict();
          return action;
        });
        await this.changes.undo(rows);
        if (this.changes.active) showToast(t('已解除屏蔽') + ' · ' + (rows.length > 1 ? rows.length : this.title), 'success');
      },
    };
  }
}

export class BlockChanges extends RecentChanges<BlockUndo> {
  // Only consecutive writes by this tab can advance an undo revision. Comparing
  // arrays would miss another tab removing and re-adding the same rule.
  private start = 0;
  private version?: number;
  private queue = Promise.resolve();
  private listenersSaved = new Set<Saved>();

  onSaved(listener: Saved) {
    this.listenersSaved.add(listener);
    return () => { this.listenersSaved.delete(listener); };
  }

  // An unrelated preference saved locally can safely advance this exact
  // revision. A gap or a rule edit elsewhere always requires a fresh check.
  settingsCommitted(keys: string[], { from, to }: { from: number; to: number }) {
    if (this.version === from && to === from + 1 &&
        !keys.some(key => ['blockedWorks', 'blockedAuthors', 'blockedAuthorWorks'].includes(key))) {
      this.version = to;
    }
  }

  private serialize(job: () => Promise<void>) {
    const pending = this.queue.then(() => this.active ? job() : undefined);
    this.queue = pending.catch(() => {});
    return pending;
  }

  private invalidate() {
    this.start++;
    this.version = undefined;
    this.update([]);
  }

  private saved(previous: number, result: Snapshot) {
    this.version = result.version;
    this.listenersSaved.forEach(notify => notify(previous, result));
    window.dispatchEvent(new Event('hp:invalidate'));
  }

  override remember(change: BlockUndo) {
    if (change.start === this.start) super.remember(change);
  }

  block(work: ApiWork, author?: string) {
    return this.serialize(async () => {
      const previous = await api.settings();
      if (!this.active) return;
      if (this.version !== previous.version) this.invalidate();
      const rule = author ? 'blockedAuthors' : 'blockedWorks';
      const value = work.source + ':' + (author ?? work.workId);
      const values = list(previous, rule);
      if (values.some(entry => author
          ? [value, author].some(name => name.toLocaleLowerCase() === entry.trim().toLocaleLowerCase())
          : entry === value || entry === JSON.stringify([work.source, work.workId]))) {
        showToast(t('已屏蔽'), 'info');
        return;
      }
      const result = await api.updateSettings({ [rule]: [...values, value] }, previous.version);
      if (!this.active) return;
      const change = new BlockUndo(this, this.start, rule, value, work.source, author ?? work.title);
      this.forget(change.key);
      this.saved(previous.version, result);
      showToast(change.label + ' · ' + change.title, 'success', change);
    });
  }

  undo(rows: BlockUndo[]) {
    return this.serialize(async () => {
      const first = rows[0]!;
      if (this.start !== first.start) throw conflict();
      try {
        const previous = await api.settings();
        if (!this.active) return;
        const values = list(previous, first.rule);
        const remove = new Set(rows.map(row => row.value));
        const next = values.filter(value => !remove.has(value));
        if (this.version !== previous.version || values.length - next.length !== remove.size) {
          this.invalidate();
          throw conflict();
        }
        const result = await api.updateSettings({ [first.rule]: next }, previous.version);
        if (!this.active) return;
        this.update(this.snapshot().filter(row => !rows.includes(row)));
        this.saved(previous.version, result);
      } catch (reason) {
        if (!this.active) return;
        if (reason instanceof ApiError && reason.status === 409) {
          this.invalidate();
          throw conflict();
        }
        for (const row of rows) this.remember(row);
        throw reason;
      }
    });
  }
}
