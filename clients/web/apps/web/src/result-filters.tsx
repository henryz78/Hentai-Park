import { useLayoutEffect, useState } from 'react';
import type { ApiChapter, ApiWork } from './api.js';
import { t } from './i18n.js';

const forms = { all: '全部', audioOnly: '纯音频', videoOnly: '带视频', mixed: '音画混合', unknown: '未标注' };
const languages = { all: '全部', chineseSpoken: '中文配音', chineseSubtitled: '中文字幕', foreignOriginal: '外语原版', unknown: '未标注' };

function match(selected: string, value: string | undefined, options: Record<string, string>) {
  return selected === 'all' || selected === (value && Object.hasOwn(options, value) && value !== 'all' ? value : 'unknown');
}

type LocalFilter = { scope: string; form: string; language: string; hide: boolean };
const visits = new Map<string, LocalFilter>();
for (const event of ['hp:session-rotated', 'hp:unauthorized', 'hp:app-locked']) {
  window.addEventListener(event, () => visits.clear());
}

export function useResultFilters(scope: string, voice: boolean, previews: boolean, hideByDefault=false, tracks=false) {
  const defaults = { scope, form: 'all', language: 'all', hide: hideByDefault };
  const [saved, update] = useState(() => !tracks && visits.get(history.state?.hpLocalFilter) || defaults);
  const state = saved.scope === scope ? saved : defaults;
  const route = location.pathname + location.search;
  useLayoutEffect(() => {
    if (tracks) return;
    let key = history.state?.hpLocalFilter;
    if (!key) {
      key = crypto.getRandomValues(new Uint32Array(4)).join('-');
      history.replaceState({ ...history.state, hpLocalFilter: key }, '');
    } else if (visits.has(key)) {
      update(visits.get(key)!);
    }
  }, [route, tracks]);
  useLayoutEffect(() => {
    if (tracks || !history.state?.hpLocalFilter) return;
    visits.set(history.state.hpLocalFilter, state);
    if (visits.size > 32) visits.delete(visits.keys().next().value!);
  }, [saved, scope, tracks]);
  const reset = () => update({ ...defaults, hide: false });
  const count = (voice ? Number(state.form !== 'all') + Number(state.language !== 'all') : 0)
    + Number(previews && state.hide);
  const select = (key: 'form' | 'language', label: string, options: Record<string, string>) => (
    <label className="reader-control-group">{t(label)}
      <select value={state[key]} onChange={e => update({ ...state, [key]: e.target.value })}>
        {Object.entries(options).map(([id, title]) => <option key={id} value={id}>{t(title)}</option>)}
      </select>
    </label>
  );
  const controls = voice || previews ? (
    <fieldset className="action-row result-filters">
      <legend>{t(tracks ? '筛选曲目' : '当前结果')}{count ? ' · ' + count : ''}</legend>
      {voice && select('form', '媒体类型', forms)}
      {voice && select('language', '语言', languages)}
      {previews && <label className="remember-filters">
        <input type="checkbox" checked={state.hide} onChange={e => update({ ...state, hide: e.target.checked })} />
        {t('隐藏预览内容')}
      </label>}
      {count > 0 && <button type="button" className="chip" onClick={reset}>{t('清除本组')}</button>}
    </fieldset>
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
  return { controls, accepts, directory, apply, reset, count };
}
