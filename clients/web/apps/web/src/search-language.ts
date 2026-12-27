// Keep automatic queries separate from explicitly requested multilingual searches.
export function searchTargets(input: string, language: string): string[] {
  const text = input.trim();
  if (!text || text.length > 128 || /[.@/]/.test(text) || (/^\S+$/.test(text) && /\d/.test(text) && /^[\x00-\x7f]+$/.test(text))) return [];
  const script = /[\u3040-\u30ff]/u.test(text) ? 'ja' : /[\u1100-\u11ff\uac00-\ud7af]/u.test(text) ? 'ko'
    : /\p{Script=Han}/u.test(text) ? 'zh' : /\p{Script=Cyrillic}/u.test(text) ? 'ru'
    : /\p{Script=Arabic}/u.test(text) ? 'ar' : /^[a-z0-9 '&+-]+$/i.test(text) && /[a-z]/i.test(text) ? 'en' : '';
  if (!script) return [];
  const raw = language.trim().toLowerCase();
  const base = raw.split(/[-_]/)[0] ?? '';
  const aliases = new Map([['english','en'],['japanese','ja'],['korean','ko'],['chinese','zh'],
    ['spanish','es'],['russian','ru'],['arabic','ar']]);
  const locale = aliases.get(base) ?? base;
  if (locale === 'zh') return /hant|tw|hk|mo/.test(raw) ? ['zh-Hant'] : script === 'zh' ? [] : ['zh-Hans'];
  return (locale === 'multi' ? ['en','ja'] : [locale]).filter(l => l !== script && ['en','ja','ko','ru','es','ar'].includes(l));
}

export function normalizeSearchTranslation(word: string | undefined, locale: string) {
  const term = word?.trim();
  if (!term || term.length > 512 || /[\u0000-\u001f\u007f-\u009f]/.test(term)) return undefined;
  return locale === 'en' && /^tik tok$/i.test(term) ? 'tiktok' : term;
}

export const knownTranslations: Record<string, Record<string,string>> = {
  "抖音": {"en": "tiktok", "ja": "ティックトック", "ko": "틱톡"},
  "原神": {"en": "genshin impact", "ja": "原神", "ko": "원신"},
  "牛头人": {"en": "ntr", "ja": "寝取り"},
  "黑丝": {"en": "black stockings", "ja": "黒スト"},
  "白丝": {"en": "white stockings", "ja": "白スト"},
  "丝袜": {"en": "stockings", "ja": "ストッキング"},
  "女仆": {"en": "maid", "ja": "メイド"},
  "人妻": {"en": "milf", "ja": "人妻"},
  "无码": {"en": "uncensored", "ja": "無修正"},
  "步兵": {"en": "uncensored", "ja": "無修正"},
  "有码": {"en": "censored"},
  "骑兵": {"en": "censored"},
  "里番": {"en": "hentai"},
  "本子": {"en": "doujinshi"},
  "巨乳": {"en": "big breasts"},
  "百合": {"en": "yuri"},
  "耽美": {"en": "yaoi"},
  "中文字幕": {"en": "chinese subtitle"},
};
