import { useState, type ReactNode } from 'react';
import { sourceProtocol } from '@hentai-park/domain-model';
import { categoryLabels } from './browse-ui.js';
import type { Source } from './api.js';
import { pluginText, t } from './i18n.js';

export function searchable(sources: Source[], scope: string) {
  return sources.filter(item => {
    if (!item.enabled || item.installed === false || item.manifest?.rankingOnly) return false;
    const caps = (item.manifest?.capabilities ?? {}) as Record<string, unknown>;
    return scope === 'metadata'
      ? item.manifest?.metadataOnly && (caps.search || caps.metadataSearch)
      : caps.search === true && !item.manifest?.metadataOnly;
  });
}

// Changes are a draft. Clearing the last checkbox never broadens the query.
export function SearchScope({ navigate, sources, excluded, empty, summary }: {
  summary: ReactNode;
  navigate: (url: string) => void;
  sources: Source[];
  excluded: unknown[];
  empty: boolean;
}) {
  const current = new URLSearchParams(location.search);
  const requested = current.getAll('sources');
  const single = current.get('source');
  const [category, setCategory] = useState(current.get('category') ?? '');
  const [kind, setKind] = useState(current.get('mediaKind') ?? '');
  const [selected, setSelected] = useState(() => single ? [single] : requested.length ? requested :
    sources.filter(item => !excluded.includes(item.source)).map(item => item.source));
  const visible = sources.filter(item => !category || item.manifest?.category === category);
  const allowed = visible.filter(item => !excluded.includes(item.source)).map(item => item.source);
  const targets = allowed.filter(id => selected.includes(id));
  const apply = (source?: string) => {
    if (!source && !targets.length) return;
    const next = new URLSearchParams(location.search);
    for (const key of ['source', 'sources', 'cursor', 'category', 'mediaKind', 'filters', 'from', 'to']) next.delete(key);
    if (kind) next.set('mediaKind', kind);
    if (source) {
      next.set('source', source);
      next.delete('view');
    } else {
      if (category) next.set('category', category);
      for (const id of targets) next.append('sources', id);
    }
    navigate('/search?' + next);
  };
  return <details className="settings-panel search-scope" open={empty || undefined}>
    <summary title={t('选择来源与内容范围')}>{summary}</summary>
    <div className="action-row">
      <label>{t('媒体类型')}
        <select value={kind} onChange={event => setKind(event.target.value)}>
          <option value="">{t('全部')}</option>
          {sourceProtocol.mediaKinds.map(value => <option key={value} value={value}>{t(value)}</option>)}
        </select>
      </label>
      <label>{t('内容分类')}
        <select value={category} onChange={event => setCategory(event.target.value)}>
          <option value="">{t('全部分类')}</option>
          {[...new Set(sources.map(item => String(item.manifest?.category ?? 'other')))].sort().map(key =>
            <option key={key} value={key}>{t(categoryLabels[key] ?? key)}</option>)}
        </select>
      </label>
    </div>
    <fieldset>
      <legend>{t('搜索来源集合')} · {targets.length} / {allowed.length}</legend>
      <div className="action-row">
        <button type="button" className="chip" disabled={!allowed.length} onClick={() => setSelected(allowed)}>{t('全选')}</button>
        <button type="button" className="chip" disabled={!targets.length} onClick={() => setSelected([])}>{t('清除本组')}</button>
      </div>
      <div className="directory-grid">
        {visible.map(item => {
          const name = pluginText(item.manifest ?? {}, String(item.manifest?.name ?? item.source));
          if (excluded.includes(item.source)) return <div key={item.source}>
            <bdi>{name}</bdi> · {t('已排除')}
            <button className="chip" type="button" onClick={() => apply(item.source)}>{t('搜索此站')}</button>
          </div>;
          return <label key={item.source}>
            <input type="checkbox" checked={selected.includes(item.source)}
              onChange={event => setSelected(event.target.checked ? [...selected, item.source] : selected.filter(id => id !== item.source))} />
            <bdi>{name}</bdi>
          </label>;
        })}
      </div>
      {!visible.length && <p role="status">{t('暂无可用的搜索站点')}</p>}
    </fieldset>
    <div className="action-row">
      <button className="primary-link" disabled={!targets.length} type="button" onClick={() => apply()}>{t('应用筛选')} · {targets.length}</button>
      <a className="chip" href="/settings?section=search" onClick={event => { event.preventDefault(); navigate('/settings?section=search'); }}>
        {t('排除聚合搜索站点')}
      </a>
    </div>
  </details>;
}
