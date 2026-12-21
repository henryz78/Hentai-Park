import { useState } from 'react';
import type { ApiChapter, ApiWork } from './api.js';
import { t } from './i18n.js';

const forms = { all: '全部', audioOnly: '纯音频', videoOnly: '带视频', mixed: '音画混合', unknown: '未标注' };
const languages = { all: '全部', chineseSpoken: '中文配音', chineseSubtitled: '中文字幕', foreignOriginal: '外语原版', unknown: '未标注' };

function match(selected: string, value: string | undefined, options: Record<string, string>) {
  return selected === 'all' || selected === (value && Object.hasOwn(options, value) && value !== 'all' ? value : 'unknown');
}

export function useResultFilters(scope: string, voice: boolean, previews: boolean, hideByDefault=false) {
  const defaults = { scope, form: 'all', language: 'all', hide: hideByDefault };
  const [saved, update] = useState(defaults);
  const state = saved.scope === scope ? saved : defaults;
  const select = (key: 'form' | 'language', label: string, options: Record<string, string>) => (
    <label className="reader-control-group">{t(label)}
      <select value={state[key]} onChange={e => update({ ...state, [key]: e.target.value })}>
        {Object.entries(options).map(([id, title]) => <option key={id} value={id}>{t(title)}</option>)}
      </select>
    </label>
  );
  const controls = voice || previews ? (
    <div className="action-row" role="group" aria-label={t('筛选')}>
      {voice && select('form', '媒体类型', forms)}
      {voice && select('language', '语言', languages)}
      {previews && <label className="remember-filters">
        <input type="checkbox" checked={state.hide} onChange={e => update({ ...state, hide: e.target.checked })} />
        {t('隐藏预览内容')}
      </label>}
    </div>
  ) : null;
  const accepts = (work: ApiWork) =>
    !(previews && state.hide && work.previewOnly) &&
    (!voice || (match(state.form, work.voiceMediaForm, forms) && match(state.language, work.voiceLanguageStatus, languages)));
  function directory(items: ApiChapter[], fallback?: string) {
    if (!voice || (state.form === 'all' && state.language === 'all')) return items;
    const mixed = items.some(n => n.nodeType === 'audio') && items.some(n => n.nodeType === 'video');
    const zh = items.filter(n => n.nodeType === 'subtitle' && n.subtitleLanguage === 'zh');
    const ids = new Set(zh.map(n => n.chapterId));
    const stems = new Set(zh.map(n => n.title.replace(/\.(srt|vtt|lrc)$/i, '')));
    return items.filter(n => {
      if (n.nodeType === 'directory') return true;
      if (n.nodeType !== 'audio' && n.nodeType !== 'video') return false;
      const caption = n.subtitleIds?.some(id => ids.has(id)) || stems.has(n.title.replace(/\.[^.]+$/, ''));
      const language = n.voiceLanguageStatus && n.voiceLanguageStatus !== 'unknown' ? n.voiceLanguageStatus : fallback;
      return (state.form === 'mixed' ? mixed : match(state.form, n.nodeType + 'Only', forms)) &&
        match(state.language, caption ? 'chineseSubtitled' : language, languages);
    });
  }
  const apply = (items: ApiWork[]) => items.filter(accepts).map(work =>
    previews && !state.hide && work.previewBlocked ? {...work,blocked:false} : work);
  return { controls, accepts, directory, apply };
}
