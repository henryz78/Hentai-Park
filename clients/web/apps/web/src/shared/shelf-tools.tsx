import { useId, useState, type ReactNode } from 'react';
import { t } from '../i18n.js';

type Props = {
  title: string;
  value: string;
  onChange: (value: string) => void;
  total: number;
  filtered: boolean;
  lookup: boolean;
  children: ReactNode;
};

/** Collapsing the tools must not reset a filter, an import, or an editor in progress. */
export function ShelfTools({title, value, onChange, total, filtered, lookup, children}: Props) {
  const [expanded, setExpanded] = useState(false);
  const id = useId();
  return (
    <div className="shelf-tools">
      {lookup && (
        <div className="shelf-lookup">
          <input type="search" aria-label={title} placeholder={title} value={value} onChange={e => onChange(e.target.value)} />
          <span className="chapter-state">{t('共 {value0} 项', {value0: total})}</span>
          <button className={'chip shelf-tool-toggle' + (filtered ? ' active' : '')}
            aria-expanded={expanded} aria-controls={id} onClick={() => setExpanded(!expanded)}>
            {t('筛选与管理')}
          </button>
        </div>
      )}
      <div id={id} className="shelf-tool-panel" data-expanded={!lookup || expanded}>{children}</div>
    </div>
  );
}
