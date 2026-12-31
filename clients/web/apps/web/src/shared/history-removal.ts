import { ApiError } from '../api.js';
import { t } from '../i18n.js';

// The server rejects the whole deletion when any confirmed timestamp changes.
// Only this response guarantees that no row was removed. A timeout does not.
export function historyConflictMessage(error: unknown): string | undefined {
  if (!(error instanceof ApiError) || error.status !== 409 || error.code !== 'CONFLICT') return;
  window.dispatchEvent(new Event('hp:invalidate'));
  return t('历史记录已变化，本次未删除。请核对后重试。');
}
