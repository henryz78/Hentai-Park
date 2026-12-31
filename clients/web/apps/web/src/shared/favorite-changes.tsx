import { api, ApiError, type LibraryEntry } from '../api.js';
import { sharedStateStore } from '../native.js';
import { RecentChanges } from './recent-changes.js';

type Change = Pick<LibraryEntry, 'source' | 'workId' | 'version' | 'favorite'> & { title: string; key: string };

export class FavoriteChanges extends RecentChanges<Change> {
  override remember(change: Change) {
    if (!this.active) return;
    const current = sharedStateStore.getSnapshot().collections[change.key];
    if (!current || current.version <= change.version) super.remember(change);
  }

  async undo(change: Change) {
    const { source, workId, favorite, version } = change;
    if (!this.active) return;
    try {
      await api.setLibrary({ source, workId, favorite: !favorite, version });
    } catch (reason) {
      if (!(reason instanceof ApiError && reason.status === 409)) {
        if (!this.snapshot().includes(change)) this.remember(change);
        throw reason;
      }
      if (this.snapshot().includes(change)) this.forget(change.key);
      throw reason;
    }
    if (this.snapshot().includes(change)) this.forget(change.key);
  }
}
