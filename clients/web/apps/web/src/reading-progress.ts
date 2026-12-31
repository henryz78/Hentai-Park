import { t } from './i18n.js';

/** Page indices are zero-based in reading history. Keep the fraction together in RTL text. */
export function readingPageLabel(index: number, total?: number | null) {
  const current = index + 1;
  const pages = total && total >= current ? current + '/' + total : String(current);
  return t('第 {value0} 页', { value0: '\u2066' + pages + '\u2069' });
}
