import { useState } from 'react';
import { categoryLabels } from './browse-ui.js';
import { t } from './i18n.js';

export function categoryTitle(id: string) {
  return Object.hasOwn(categoryLabels, id) ? t(categoryLabels[id]!) : id;
}

export function useSiteFilters<T>(
  rows: T[],
  categoryOf: (row: T) => string,
  keywords: (row: T) => unknown[],
  disabled: boolean,
  onChange?: () => void,
) {
  const [query, setQuery] = useState('');
  const [category, setCategory] = useState('');
  const term = query.trim().toLowerCase();
  const categories = new Set(rows.map(categoryOf));
  if (category) categories.add(category);
  const visible = rows.filter((row) => {
    const id = categoryOf(row);
    return (
      (!category || category === id) &&
      (!term ||
        [...keywords(row), id, categoryTitle(id)].some((text) =>
          String(text ?? '')
            .toLowerCase()
            .includes(term),
        ))
    );
  });
  const reset = () => {
    setQuery('');
    setCategory('');
    onChange?.();
  };
  const active = Boolean(category || term);
  const controls = (
    <div className="form-row site-filters">
      <input
        type="search"
        placeholder={t('搜索站点')}
        aria-label={t('搜索站点')}
        disabled={disabled}
        value={query}
        onChange={(event) => {
          setQuery(event.target.value);
          onChange?.();
        }}
      />
      <select
        aria-label={t('全部分类')}
        value={category}
        disabled={disabled}
        onChange={(event) => {
          setCategory(event.target.value);
          onChange?.();
        }}
      >
        <option value="">{t('全部分类')}</option>
        {Array.from(categories, (id) => (
          <option key={id} value={id}>
            {categoryTitle(id)}
          </option>
        ))}
      </select>
      {active && (
        <button type="button" className="chip" disabled={disabled} onClick={reset}>
          {t('清除筛选')}
        </button>
      )}
      <span role="status">{visible.length ? visible.length + ' / ' + rows.length : t('没有找到')}</span>
    </div>
  );
  return { visible, controls, active, reset };
}
