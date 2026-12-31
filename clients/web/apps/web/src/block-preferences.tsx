import { useId, useRef, useState } from 'react';
import { blockPresets, knownAliasesForRule, validateBlockRule } from '@hentai-park/domain-model';
import { t } from './i18n.js';

// Keep the draft exactly as entered. Empty lines are harmless to the matcher and
// removing them while typing causes cursor jumps and merges pasted rules.
const lines = (value: string) => value.replace(/\r\n?/g, '\n').split('\n');

const uniqueLines = (value: unknown): string[] => Array.isArray(value)
  ? [...new Set(value.map(item => String(item).trim()).filter(Boolean))] : [];

function normalizeAliases(entries: Record<string, unknown>) {
  return Object.fromEntries(Object.entries(entries).map(([key, values]) => [key.trim(), uniqueLines(values)]).filter(([key]) => key));
}

// Match the server's accepted legacy work identities as well as source:id.
function checkWorks(works: string[], legacy: boolean) {
  for (const work of works) {
    if (/^[^\s:]+:\S.*$/u.test(work)) continue;
    if (legacy) {
      try {
        const id = JSON.parse(work);
        if (Array.isArray(id) && id.length === 2 && id.every(v => typeof v === 'string' && v.trim())) continue;
      } catch { /* invalid work identity */ }
    }
    throw new Error(t('作品请按每行一个 source:id 填写。'));
  }
}

export function normalizeBlockDraft(patch: Record<string, unknown>) {
  for (const key of ['blockedWords', 'blockedAuthors', 'blockedWorks']) {
    if (Object.hasOwn(patch, key)) patch[key] = uniqueLines(patch[key]);
  }
  for (const word of (patch.blockedWords ?? []) as string[]) {
    const issue = validateBlockRule(word);
    if (issue) throw new Error(t(issue));
  }
  if (patch.blockedWorks) checkWorks(patch.blockedWorks as string[], true);
  if (patch.blockedAuthorWorks) {
    const links = normalizeAliases(patch.blockedAuthorWorks as Record<string, unknown>);
    for (const works of Object.values(links)) checkWorks(works as string[], false);
    patch.blockedAuthorWorks = links;
  }
  if (patch.blockedTagAliases) patch.blockedTagAliases = normalizeAliases(patch.blockedTagAliases as Record<string, unknown>);
  if (patch.blockPresets) {
    patch.blockPresets = Object.fromEntries(Object.entries(patch.blockPresets as Record<string, Record<string, unknown>>)
      .map(([id, preset]) => [id, {
        ...preset,
        ...(preset.entries ? {entries: uniqueLines(preset.entries)} : {}),
        ...(preset.strongEntries ? {strongEntries: uniqueLines(preset.strongEntries)} : {}),
        ...(preset.aliases ? {aliases: normalizeAliases(preset.aliases as Record<string, unknown>)} : {}),
      }]));
  }
}

export function BlockPreferences({
  settings,
  onChange,
}: {
  settings: Record<string, unknown>;
  onChange: (patch: Record<string, unknown>) => void;
}) {
  const blockedWords = Array.isArray(settings.blockedWords) ? (settings.blockedWords as string[]) : [];
  const shownWords = uniqueLines(blockedWords);
  const aliases = (settings.blockedTagAliases ?? {}) as Record<string, string[]>;
  const presets = (settings.blockPresets ?? {}) as Record<string, Record<string, unknown>>;
  const authorWorks = (settings.blockedAuthorWorks ?? {}) as Record<string, string[]>;

  const [ruleDraft, setRuleDraft] = useState('');
  const [ruleScope, setRuleScope] = useState<'tag' | 'title' | 'author' | 'regex'>('tag');
  const [ruleError, setRuleError] = useState('');

  const hint = useId();
  const input = useRef<HTMLInputElement>(null);
  const example = { tag: 'artist:Demo', title: 'Travel', author: 'Studio Demo', regex: '^Travel [0-9]+' }[ruleScope];
  const authors = uniqueLines(settings.blockedAuthors);

  const addStructuredRule = () => {
    const clean = ruleDraft.trim();
    if (!clean) {
      setRuleError(t('请输入有效的屏蔽词'));
      input.current?.focus();
      return;
    }
    const candidate = ruleScope === 'tag' ? clean : `${ruleScope}:${clean}`;
    const validation = validateBlockRule(candidate);
    if (validation !== null || shownWords.includes(candidate)) {
      setRuleError(t(validation ?? '这条屏蔽规则已存在。'));
      input.current?.focus();
      return;
    }
    setRuleError('');
    const autoAliases = knownAliasesForRule(candidate);
    onChange({
      blockedWords: [...blockedWords, candidate],
      ...(autoAliases.length
        ? { blockedTagAliases: { ...aliases, [candidate]: [...new Set([...(aliases[candidate] ?? []), ...autoAliases])] } }
        : {}),
    });
    setRuleDraft('');
  };

  return (
    <>
      <section className="block-rule-editor">
        <div className="form-row" style={{ margin: 0 }}>
          <label>
            {t('规则类型')}
            <select value={ruleScope} onChange={(e) => {
              setRuleScope(e.target.value as typeof ruleScope);
              setRuleError('');
            }}>
              <option value="tag">{t('标签')}</option>
              <option value="title">{t('标题包含')}</option>
              <option value="author">{t('作者 / 社团')}</option>
              <option value="regex">{t('正则表达式')}</option>
            </select>
          </label>
          <label style={{ flex: 1 }}>
            {t('新增屏蔽规则')}
            <input
              ref={input}
              aria-invalid={!!ruleError}
              aria-describedby={hint}
              dir="auto"
              value={ruleDraft}
              onChange={(e) => {
                setRuleDraft(e.target.value);
                setRuleError('');
              }}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
                  e.preventDefault();
                  addStructuredRule();
                }
              }}
            />
          </label>
          <button type="button" className="chip" onClick={addStructuredRule}>
            {t('添加规则')}
          </button>
        </div>
        <div id={hint}>
          {ruleError && <p role="alert">{ruleError}</p>}
          <small className="muted">{t('例如 {example}', { example: '\u2066' + example + '\u2069' })}</small>
        </div>
        {shownWords.length > 0 ? (
          <div className="multi-pill-group">
            {shownWords.map((word) => (
              <button
                key={word}
                type="button"
                className="chip"
                aria-label={t('移除屏蔽规则「{rule}」', { rule: word })}
                title={t('点击移除此屏蔽规则')}
                onClick={() => onChange({ blockedWords: blockedWords.filter(w => w.trim() !== word) })}
              >
                <span>{word}</span>
                <span aria-hidden="true">×</span>
              </button>
            ))}
          </div>
        ) : null}
      </section>

      {shownWords.length > 0 && <details className="block-rule-options">
        <summary>{t('屏蔽词别名')}</summary>
        {shownWords.map((entry) => (
          <label key={entry}>
            <span>
              {entry}
              {knownAliasesForRule(entry).length ? (
                <button
                  type="button"
                  className="chip"
                  style={{ marginInlineStart: 8 }}
                  onClick={() =>
                    onChange({
                      blockedTagAliases: {
                        ...aliases,
                        [entry]: [...new Set([...(aliases[entry] ?? []), ...knownAliasesForRule(entry)])],
                      },
                    })
                  }
                >
                  {t('填入常见同义词')}
                </button>
              ) : null}
            </span>
            <textarea
              aria-label={entry + ' ' + t('别名')}
              value={(aliases[entry] ?? []).join('\n')}
              onChange={(event) => onChange({ blockedTagAliases: { ...aliases, [entry]: lines(event.target.value) } })}
            />
          </label>
        ))}
      </details>}

      {authors.length > 0 && <details className="block-rule-options">
        <summary>{t('作者关联作品')}</summary>
        {authors.map((author) => (
          <label key={author}>
            {author}
            <textarea
              aria-label={author + ' ' + t('关联作品')}
              placeholder="source:id"
              value={(authorWorks[author] ?? []).join('\n')}
              onChange={(event) =>
                onChange({ blockedAuthorWorks: { ...authorWorks, [author]: lines(event.target.value) } })
              }
            />
          </label>
        ))}
      </details>}

      <h2 className="block-preset-title">{t('10大常见雷点预设包')}</h2>
      {blockPresets.map((preset) => {
        const config = presets[preset.id] ?? {};
        const update = (patch: Record<string, unknown>) =>
          onChange({ blockPresets: { ...presets, [preset.id]: { ...config, ...patch } } });
        return (
          <details key={preset.id} className="block-rule-options">
            <summary>
              <span>{t(preset.name)}</span>
              <small className="muted" style={{ marginInlineStart: 8 }}>
                {config.on === true ? t('已启用') : ''}
              </small>
            </summary>
            {(['on', 'title', 'strong'] as const).map((key, index) => (
              <label key={key}>
                <input
                  type="checkbox"
                  checked={config[key] === true}
                  onChange={(event) => update({ [key]: event.target.checked })}
                />
                {t(['启用预设', '同时匹配标题', '启用强规则'][index]!)}
              </label>
            ))}
            {(['entries', 'strongEntries'] as const).map((key) => (
              <label key={key}>
                {t(key === 'entries' ? '屏蔽词' : '强规则')}
                <textarea
                  value={((config[key] ?? preset[key]) as readonly string[]).join('\n')}
                  onChange={(event) => update({ [key]: lines(event.target.value) })}
                />
              </label>
            ))}
            <details>
              <summary>{t('别名')}</summary>
              {uniqueLines(config.entries ?? preset.entries).map((entry) => (
                <label key={entry}>
                  {entry}
                  <textarea
                    value={((config.aliases as Record<string, string[]> | undefined)?.[entry] ?? []).join('\n')}
                    onChange={(event) =>
                      update({ aliases: { ...((config.aliases as object) ?? {}), [entry]: lines(event.target.value) } })
                    }
                  />
                </label>
              ))}
            </details>
            <button
              type="button"
              className="chip"
              onClick={() => update({ entries: [...preset.entries], strongEntries: [...preset.strongEntries], aliases: {} })}
            >
              {t('恢复默认规则')}
            </button>
          </details>
        );
      })}
    </>
  );
}
