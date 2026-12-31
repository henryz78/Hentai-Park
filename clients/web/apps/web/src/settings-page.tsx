import { useContext, useEffect, useLayoutEffect, useRef, useState, type KeyboardEvent, type MouseEvent, type ReactNode } from 'react';
import { StatusMessage, confirmAction, hexToSeedColor, seedColorToHex, showToast } from '@hentai-park/design-system';
import { api } from './api.js';
import { BlockPreferences, normalizeBlockDraft } from './block-preferences.js';
import { CollectionPreferences } from './collection-preferences.js';
import { BackupControls, useBackupDraft } from './settings-backup.js';
import { InstanceAccount, InstanceNetwork } from './instance-settings.js';
import { SettingsIndex } from './settings-index.js';
import { SourceOrderPreferences } from './home-preferences.js';
import { languageNames, t } from './i18n.js';
import { LanguageTools } from './language-tools.js';
import { SoftwareUpdates } from './software-updates.js';
import { MaintenanceStatus } from './maintenance-status.js';
import { resolveThemePreference, setThemeMode } from './native.js';
import { PageHeader, StateView, errorMessage, useAsync } from './page-ui.js';
import { PreferenceFields, comicKeys, novelKeys } from './preference-fields.js';
import { TavernConnectionEditor } from './tavern-connections.js';
import { RecentChangesPanel } from './shared/recent-changes.js';
import { TabChangesContext } from './shared/tab-changes.js';
import { RuntimeSettings } from './runtime-settings.js';
import { StorageControls } from './storage-controls.js';

import { ActiveRoot, settingsSectionTitles } from './app/app-context.js';
export { settingsSectionTitles };

const SEED_PRESETS = ['#c96442', '#b8862f', '#5f8a62', '#4f6fb8', '#8a5c9e', '#c25878'];

const settingsKeyGroups: Record<string, string[]> = {
  appearance: ['theme', 'seedColor', 'language', 'gridColumns', 'previewColumns', 'homePreferLatest', 'albumColumns', 'albumCollapsed', 'homeSourceOrder', 'homeHiddenSources'],
  reading: [...comicKeys, ...novelKeys, 'novelSpeechRate'],
  playback: ['playbackRate', 'danmakuArea', 'voiceBackgroundPlayback'],
  shortVideo: ['shortVideoPreloadCount', 'shortVideoRetainedCount'],
  shelf: ['pdfPagesPerFile', 'askCategoryOnFavorite', 'librarySort', 'librarySortAsc', 'libraryDisplay', 'historyDisplay', 'downloadDisplay', 'libraryFilterKind', 'libraryFilterDownloaded', 'libraryFilterUnread', 'badgeUnread', 'badgeDownloaded', 'badgeSource', 'libraryUpdateHours', 'updateOnlyMultiChapter', 'updateSkipUnread', 'updateSkipNotStarted', 'autoDownloadNew', 'deleteAfterRead', 'siteConcurrency', 'taskConcurrency', 'pageConcurrency'],
  search: ['autoTranslateContent', 'autoTranslateSearch', 'tagDownloadReminders', 'contentTranslationEnabled', 'translateTargets', 'aggregateExcluded', 'tagDownloadIgnoredSources'],
  network: ['dataSavingMode', 'imageConcurrency', 'autoSourceUpdates'],
  privacy: ['incognito', 'onlineSearchSuggestions', 'coverBlur', 'appLockEnabled', 'appLockAfter', 'ageConfirmed'],
  subscriptions: ['subscriptionsEnabled', 'subscriptionIntervalMs', 'notificationsEnabled'],
  filter: ['hidePreviews', 'blockedWords', 'blockedAuthors', 'blockedWorks', 'blockedTagAliases', 'blockPresets', 'blockedAuthorWorks'],
  storage: ['cacheLimitMb'],
  backup: ['autoBackupHours', 'autoBackupKeep'],
};

const stableValue = (value: unknown) => JSON.stringify(value, (_key, item) => {
  if (!item || typeof item !== 'object' || Array.isArray(item)) return item;
  return Object.fromEntries(Object.entries(item as Record<string, unknown>).sort(([a], [b]) => a.localeCompare(b)));
});

// The textareas display missing and empty rule lists identically. Keep raw
// lines while typing, but compare the values that would actually be saved.
function sameSetting(key: string, a: unknown, b: unknown) {
  if (['blockedWords', 'blockedAuthors', 'blockedWorks'].includes(key)) {
    const lines = (value: unknown) => Array.isArray(value) ? value.filter(line => String(line).trim()) : value ?? [];
    return stableValue(lines(a)) === stableValue(lines(b));
  }
  return stableValue(a) === stableValue(b);
}

export function SettingsPage({ navigate }: { navigate: (url: string) => void }) {
  const backupDraft = useBackupDraft();
  const state = useAsync(() => Promise.all([api.session.get(), api.settings(), api.diagnostics()]), []);
  const [settings, setSettings] = useState<Record<string, unknown>>({});
  const [savedSettings, setSavedSettings] = useState<Record<string, unknown>>({});
  const [version, setVersion] = useState<number>();
  const [saveMessage, setSaveMessage] = useState('');
  const [pinDraft, setPinDraft] = useState('');
  const [currentPin, setCurrentPin] = useState('');
  const [hasPin, setHasPin] = useState(false);
  const [busy, setBusy] = useState(false);
  const [savingPreference, setSavingPreference] = useState(false);
  const writing = busy || savingPreference;
  const [external, setExternal] = useState(false);
  const currentVersion = useRef(version);
  currentVersion.current = version;

  // Mount inputs with their saved values. A retry of the same revision must
  // leave the draft alone, including when the first revision was zero.
  useLayoutEffect(() => {
    if (!state.data) return;
    const [session, snapshot] = state.data;
    setHasPin(session.hasPin === true);
    if (currentVersion.current !== undefined) {
      if (currentVersion.current !== snapshot.version) setExternal(true);
      return;
    }
    setSettings(snapshot.settings);
    setSavedSettings(snapshot.settings);
    setVersion(snapshot.version);
  }, [state.data]);

  useEffect(() => {
    const check = (event: Event) => {
      const types = (event as CustomEvent<{eventTypes?: string[]}>).detail?.eventTypes;
      if (types && !types.some(type => ['sync.required', 'account.updated', 'backup.restored'].includes(type))) return;
      void api
        .settings()
        .then((value) => {
          if (currentVersion.current !== undefined && value.version !== currentVersion.current) setExternal(true);
        })
        .catch((error) => setSaveMessage(errorMessage(error)));
    };
    window.addEventListener('hp:server-update', check);
    window.addEventListener('hp:invalidate', check);
    return () => {
      window.removeEventListener('hp:server-update', check);
      window.removeEventListener('hp:invalidate', check);
    };
  }, []);

  const reload = async () => {
    if (!(await confirmAction(t('重新读取服务端设置将丢弃当前未保存修改，继续？')))) return;
    try {
      const value = await api.settings();
      setSettings(value.settings);
      setSavedSettings(value.settings);
      setVersion(value.version);
      currentVersion.current = value.version;
      setExternal(false);
      setSaveMessage(t('已加载最新设置'));
    } catch (error) {
      setSaveMessage(errorMessage(error));
    }
  };

  const dirty = (key: string) => !sameSetting(key, settings[key], savedSettings[key]);
  const unsaved = Object.keys(settingsKeyGroups).filter(section => settingsKeyGroups[section]!.some(dirty));

  useEffect(() => {
    if (!unsaved.length) return;
    const warn = (event: BeforeUnloadEvent) => {
      event.preventDefault();
      event.returnValue = true;
    };
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [unsaved.length]);

  const discardSection = () => {
    if (writing) return;
    if (active === 'privacy') {
      setCurrentPin('');
      setPinDraft('');
    }
    setSettings(current => {
      const next = { ...current };
      for (const key of settingsKeyGroups[active] ?? []) {
        if (Object.hasOwn(savedSettings, key)) next[key] = savedSettings[key];
        else delete next[key];
      }
      return next;
    });
    setSaveMessage('');
  };

  // A write returns the complete server snapshot. Preserve other sections and any edits made in flight.
  function mergeSaved(latest: Record<string, unknown>, submitted: Record<string, unknown>) {
    setSavedSettings(latest);
    setSettings(prior => {
      const next = { ...latest };
      for (const [key, value] of Object.entries(prior)) {
        const baseline = Object.hasOwn(submitted, key) ? settings[key] : savedSettings[key];
        if (!sameSetting(key, value, baseline)) next[key] = value;
      }
      return next;
    });
  }

  const { blocks } = useContext(TabChangesContext);
  useLayoutEffect(() => blocks.onSaved((previous, result) => {
    if (currentVersion.current !== previous || unsaved.includes('filter')) {
      setExternal(true);
      return;
    }
    mergeSaved(result.settings, {});
    setVersion(result.version);
    currentVersion.current = result.version;
    setSaveMessage('');
  }));

  const pinRequired = !hasPin && !state.data?.[0].hasInstanceCredential;
  const savePinFirst = settings.appLockEnabled !== true && (pinRequired || (!hasPin && pinDraft.length > 0));
  const save = async () => {
    if (writing || external || version === undefined) return;
    const invalid = document.querySelector<HTMLInputElement>('.settings-section-content input:invalid:not(#privacy-pin)');
    if (invalid) {
      let ancestor: HTMLElement | null = invalid.parentElement;
      while (ancestor) {
        if (ancestor instanceof HTMLDetailsElement) ancestor.open = true;
        ancestor = ancestor.parentElement;
      }
      invalid.reportValidity();
      invalid.focus();
      return;
    }
    setBusy(true);
    setSaveMessage(t('正在保存…'));
    try {
      const allowed = new Set(settingsKeyGroups[active] ?? []);
      const patch = Object.fromEntries(Object.entries(settings).filter(([key, value]) =>
        allowed.has(key) && !sameSetting(key, value, savedSettings[key])));
      if (!Object.keys(patch).length) {
        setSaveMessage(t('没有需要保存的更改'));
        return;
      }
      if (active === 'filter') normalizeBlockDraft(patch);
      const value = await api.updateSettings(patch, version);
      mergeSaved(value.settings, patch);
      setVersion(value.version);
      currentVersion.current = value.version;
      setExternal(false);
      setSaveMessage(t('已保存 {section}', { section: t(titles[active]) }));
      if (patch.ageConfirmed === false) window.dispatchEvent(new Event('hp:recheck-session'));
    } catch (error) {
      setSaveMessage(errorMessage(error));
    } finally {
      setBusy(false);
    }
  };

  const saveAppLockPin = async () => {
    if (writing) return;
    if (pinDraft.trim().length < 4) {
      setSaveMessage(t('应用锁 PIN 至少需要 4 个字符。'));
      return;
    }
    setBusy(true);
    try {
      const res = await api.session.setAppLockPin(pinDraft.trim(), hasPin ? currentPin : undefined);
      setHasPin(res.configured);
      setCurrentPin('');
      setPinDraft('');
      setSaveMessage('');
      showToast(t('应用锁 PIN 已更新'), 'success');
    } catch (err) {
      setSaveMessage(errorMessage(err));
    } finally {
      setBusy(false);
    }
  };

  const requested = new URLSearchParams(window.location.search).get('section') ?? '';
  type Section = keyof typeof settingsSectionTitles;
  const section = Object.hasOwn(settingsSectionTitles, requested) ? requested as Section : undefined;
  const active: Section = section ?? 'appearance';
  const titles = settingsSectionTitles;

  const visible = useContext(ActiveRoot);
  const layout = useRef<HTMLDivElement>(null);
  const previousSection = useRef(section);
  useLayoutEffect(() => {
    if (!visible) {
      // Reopening the root is not a Back action from a settings detail.
      previousSection.current = undefined;
      setCurrentPin('');
      setPinDraft('');
      return;
    }
    if (!state.data || version === undefined) return;
    const previous = previousSection.current;
    if (previous === 'privacy' && previous !== section) {
      setCurrentPin('');
      setPinDraft('');
    }
    previousSection.current = section;
    if (previous === section || !window.matchMedia('(max-width: 900px)').matches) return;
    const selector = section ? '.settings-section-content h1'
      : `.settings-index-link[href="/settings?section=${previous}"]`;
    const target = layout.current?.querySelector<HTMLElement>(selector);
    if (!target) return;
    if (section) target.tabIndex = -1;
    target.focus({preventScroll: true});
  }, [visible, section, state.data, version]);
  const link = (event: MouseEvent<HTMLAnchorElement>) => {
    if (event.button === 0 && !event.ctrlKey && !event.metaKey && !event.shiftKey && !event.altKey) {
      event.preventDefault();
      navigate(event.currentTarget.getAttribute('href')!);
    }
  };

  const immediateLabels: Record<string, string> = {
    theme: '主题', seedColor: '主题强调色', language: '界面语言', incognito: '无痕模式',
    homeCategories: '首页内容与顺序', domainOrder: '首页内容与顺序',
  };
  const immediateSetting = async (key: string, value: unknown, label = immediateLabels[key] ?? key) => {
    if (writing || external || version === undefined) return;
    if (key === 'appLockEnabled' && value === true && savePinFirst) return;
    const previousTheme = resolveThemePreference(settings.theme);
    if (key === 'theme') setThemeMode(resolveThemePreference(value));
    // The shared preferences provider applies the committed palette, including
    // browser chrome. A rejected PATCH must leave the previous palette intact.
    setSavingPreference(true);
    try {
      const result = await api.updateSettings({ [key]: value }, currentVersion.current);
      currentVersion.current = result.version;
      setVersion(result.version);
      mergeSaved(result.settings, { [key]: value });
      if (key === 'theme') setThemeMode(resolveThemePreference(result.settings.theme));
      setExternal(false);
      setSaveMessage('');
      showToast(t('已保存 {section}', { section: t(label) }), 'success');
    } catch (error) {
      if (key === 'theme') setThemeMode(previousTheme);
      setSaveMessage(errorMessage(error));
    } finally {
      setSavingPreference(false);
    }
  };

  // Disabled form controls drop keyboard focus in several browsers. Keep the
  // current control reachable during a short write and guard activation instead.
  const immediateControl = (unavailable = false) => ({
    disabled: external || unavailable,
    'aria-disabled': writing || external || unavailable,
    onMouseDown: (event: MouseEvent) => { if (writing) event.preventDefault(); },
    onClick: (event: MouseEvent) => { if (writing) event.preventDefault(); },
    onKeyDown: (event: KeyboardEvent) => {
      if (writing && !event.ctrlKey && !event.metaKey && !['Tab', 'Escape'].includes(event.key)) event.preventDefault();
    },
  });

  const field = (key: string, label: string, checked: boolean) => (
    <label className="settings-toggle">
      <span>{t(label)}</span>
      <input
        type="checkbox"
        role={key === 'ageConfirmed' ? undefined : 'switch'}
        checked={checked}
        {...immediateControl(key === 'ageConfirmed' ? busy : key === 'appLockEnabled' && savePinFirst)}
        aria-describedby={key === 'appLockEnabled' && !hasPin ? 'privacy-pin-hint' : undefined}
        onChange={(event) =>
          key === 'ageConfirmed'
            ? setSettings((prior) => ({ ...prior, [key]: event.target.checked }))
            : void immediateSetting(key, event.target.checked, label)
        }
      />
    </label>
  );

  const saveButton = unsaved.includes(active) && (
    <div className="action-row settings-save" data-dirty={unsaved.includes(active)}>
      <button className="primary-link" aria-disabled={writing || external} disabled={busy || external || !unsaved.includes(active)} onClick={() => void save()}>
        {t('保存设置')}
      </button>
      <button type="button" className="chip" disabled={busy} aria-disabled={writing} onClick={discardSection}>{t('撤销')}</button>
      <span role="status">{t(titles[active])} · {t('尚未保存')}</span>
    </div>
  );

  const accentHex = seedColorToHex(settings.seedColor as number | string | undefined) ?? '#c96442';
  const customColor = useRef<HTMLInputElement>(null);
  useLayoutEffect(() => {
    const input = customColor.current;
    if (!input) return;
    // Native pickers can emit many input events during one drag. Only the
    // committed change should write settings, and a cancellation writes nothing.
    const commit = () => {
      const value = input.value;
      input.value = accentHex;
      if (value !== accentHex) void immediateSetting('seedColor', hexToSeedColor(value));
    };
    input.addEventListener('change', commit);
    return () => input.removeEventListener('change', commit);
  });
  useLayoutEffect(() => {
    if (customColor.current) customColor.current.value = accentHex;
  }, [accentHex]);
  const accentNames = [t('赤陶色'), t('琥珀色'), t('苔绿色'), t('靛蓝色'), t('紫罗兰色'), t('玫瑰色')];
  let content: ReactNode;
  switch (active) {
    case 'appearance':
      content = (
        <section className="settings-panel">
          <fieldset className="theme-options">
            <legend>{t('主题')}</legend>
            <div className="action-row">
              {(
                [
                  ['light', '浅色'],
                  ['dark', '深色'],
                  ['system', '跟随系统'],
                ] as const
              ).map(([value, label]) => (
                <button
                  key={value}
                  className="chip"
                  aria-pressed={(settings.theme ?? 'dark') === value}
                  aria-disabled={writing || external}
                  onClick={() => void immediateSetting('theme', value)}
                >
                  {t(label)}
                </button>
              ))}
            </div>
          </fieldset>

          <fieldset className="theme-options accent-options">
            <legend>{t('主题强调色')}</legend>
            <div className="action-row">
              {SEED_PRESETS.map((hex, index) => {
                const selectedSwatch = accentHex === hex;
                return (
                  <button
                    key={hex}
                    type="button"
                    className="accent-swatch"
                    aria-label={accentNames[index]}
                    title={hex}
                    aria-pressed={selectedSwatch}
                    aria-disabled={writing || external}
                    onClick={() => void immediateSetting('seedColor', hexToSeedColor(hex))}
                    style={{ color: hex }}
                  >
                    <span className="accent-name">{accentNames[index]}</span>
                  </button>
                );
              })}
              <label className="accent-custom">
                <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
                  <path d="m14 6 3-3a3 3 0 0 1 4 4l-3 3M10 6l8 8M12 8 3 17v4h4l9-9" />
                </svg>
                <input
                  type="color"
                  aria-label={t('自定义强调色')}
                  title={t('自定义强调色')}
                  ref={customColor}
                  defaultValue={accentHex}
                  {...immediateControl()}
                />
                <span className="accent-name">{t('自定义强调色')} <bdi dir="ltr">{accentHex}</bdi></span>
              </label>
            </div>
          </fieldset>

          <label>
            {t('界面语言')}
            <select
              value={String(settings.language ?? '')}
              {...immediateControl()}
              onChange={(event) => void immediateSetting('language', event.target.value)}
            >
              <option value="">{t('跟随系统')}</option>
              {Object.entries(languageNames).map(([key, label]) => (
                <option key={key} value={key}>
                  {label}
                </option>
              ))}
            </select>
          </label>

          <PreferenceFields
            keys={['gridColumns', 'previewColumns', 'homePreferLatest', 'albumColumns', 'albumCollapsed']}
            settings={settings}
            onChange={(patch) => setSettings({ ...settings, ...patch })}
          />
          <details className="advanced-options">
            <summary>{t('首页内容与顺序')}</summary>
            <CollectionPreferences kind="home" settings={settings} disabled={busy || external} pending={savingPreference} onChange={(patch) => {
              const [key, value] = Object.entries(patch)[0]!;
              void immediateSetting(key, value);
            }} />
            <SourceOrderPreferences settings={settings} onChange={(patch) => setSettings({ ...settings, ...patch })} />
          </details>
          {saveButton}
        </section>
      );
      break;

    case 'reading':
      content = (
        <section className="settings-panel reading-settings">
          <details className="preference-settings-group" open>
            <summary>{t('漫画阅读')}</summary>
            <div className="preference-group-fields">
              <PreferenceFields keys={comicKeys} settings={settings} onChange={(patch) => setSettings({ ...settings, ...patch })} />
              <button
                type="button"
                className="chip"
                onClick={() => setSettings(current => ({
                  ...current,
                  readerDim: 0,
                  readerWarm: 0,
                  readerGrayscale: false,
                  readerInvert: false,
                }))}
              >
                {t('重置滤镜')}
              </button>
            </div>
          </details>
          <details className="preference-settings-group">
            <summary>{t('小说阅读')}</summary>
            <div className="preference-group-fields">
              <PreferenceFields keys={novelKeys} settings={settings} onChange={(patch) => setSettings({ ...settings, ...patch })} />
              <label>
                {t('朗读速度')}
                <input
                  type="number"
                  min={0.5}
                  max={2}
                  step={0.1}
                  value={Number(settings.novelSpeechRate ?? 1)}
                  onChange={(event) => setSettings({ ...settings, novelSpeechRate: Number(event.target.value) })}
                />
              </label>
            </div>
          </details>
          {saveButton}
        </section>
      );
      break;

    case 'tavern':
      content = (
        <section className="settings-panel">
          <TavernConnectionEditor />
        </section>
      );
      break;

    case 'playback':
    case 'shortVideo':
      content = (
        <section className="settings-panel">
          <PreferenceFields
            keys={active === 'shortVideo'
              ? ['shortVideoPreloadCount', 'shortVideoRetainedCount']
              : ['playbackRate', 'danmakuArea', 'voiceBackgroundPlayback']}
            settings={settings}
            onChange={(patch) => setSettings({ ...settings, ...patch })}
          />
          {saveButton}
        </section>
      );
      break;

    case 'shelf':
      content = (
        <section className="settings-panel">
          <div className="action-row">
            <a className="chip" href="/library" onClick={link}>
              {t('收藏')}
            </a>
            <a className="chip" href="/library#library-management" onClick={link}>
              {t('管理分类')}
            </a>
            <a className="chip" href="/downloads" onClick={link}>
              {t('查看后台下载与进度')}
            </a>
          </div>
          <RuntimeSettings settings={settings} onChange={setSettings} section="downloads" />
          <PreferenceFields
            keys={[
              'pdfPagesPerFile',
              'askCategoryOnFavorite',
              'librarySort',
              'librarySortAsc',
              'libraryDisplay',
              'historyDisplay',
              'downloadDisplay',
              'libraryFilterKind',
              'libraryFilterDownloaded',
              'libraryFilterUnread',
              'badgeUnread',
              'badgeDownloaded',
              'badgeSource',
              'libraryUpdateHours',
              'updateOnlyMultiChapter',
              'updateSkipUnread',
              'updateSkipNotStarted',
              'autoDownloadNew',
              'deleteAfterRead',
            ]}
            settings={settings}
            onChange={(patch) => setSettings({ ...settings, ...patch })}
          />
          {saveButton}
        </section>
      );
      break;

    case 'search':
      content = (
        <>
          <section className="settings-panel">
            <PreferenceFields
              keys={['autoTranslateContent', 'autoTranslateSearch', 'tagDownloadReminders']}
              settings={settings}
              onChange={(patch) =>
                setSettings({ ...settings, ...patch,
                  ...(patch.autoTranslateContent === true || patch.autoTranslateSearch === true ? { contentTranslationEnabled: true } : {}),
                  ...(patch.tagDownloadReminders === true ? { tagDownloadIgnoredSources: [] } : {}) })
              }
            />
            <p>{t('按站点语言补充译词，无痕模式下暂停')}</p>
            <CollectionPreferences kind="languages" settings={settings} onChange={(patch) => setSettings({ ...settings, ...patch })} />
            <CollectionPreferences kind="sources" settings={settings} onChange={(patch) => setSettings({ ...settings, ...patch })} />
            {saveButton}
            {field('contentTranslationEnabled', '启用内容和多语言搜索翻译', settings.contentTranslationEnabled === true)}
            <p>{t('手动或自动翻译时，文字会发送至 Google 翻译。若遇限流或连接故障，文字会发送至微软翻译。原文始终保留。')}</p>
          </section>
          <LanguageTools />
        </>
      );
      break;

    case 'network':
      content = (
        <section className="settings-panel">
          <PreferenceFields
            keys={['dataSavingMode', 'imageConcurrency', 'autoSourceUpdates']}
            settings={settings}
            onChange={(patch) => setSettings({ ...settings, ...patch })}
          />
          <div className="action-row">
            {saveButton}
            <a className="secondary-link" href="/sources" onClick={link}>
              {t('管理站点与验证状态')}
            </a>
          </div>
        </section>
      );
      break;

    case 'privacy':
      content = (
        <section className="settings-panel">
          <label className="settings-toggle settings-incognito">
            <span>
              <strong>{t('无痕模式')}</strong>
              <small>{t('暂停记录历史、阅读进度与已读状态')}</small>
              <small>{t('暂停在线联想和自动联网检查。酒馆临时会话不会保存。')}</small>
            </span>
            <input
              type="checkbox"
              role="switch"
              checked={settings.incognito === true}
              {...immediateControl()}
              onChange={(event) => void immediateSetting('incognito', event.target.checked)}
            />
          </label>
          {field('onlineSearchSuggestions', '在线搜索联想', settings.onlineSearchSuggestions === true)}
          <p>{t('开启后，输入中的关键词、链接或编号会发送给本实例，并可能发送给站点。无痕模式下暂停。')}</p>
          {field('coverBlur', '模糊封面', settings.coverBlur === true)}
          {field('appLockEnabled', '启用应用锁', settings.appLockEnabled === true)}
          {settings.appLockEnabled === true && (
            <PreferenceFields
              keys={['appLockAfter']}
              settings={settings}
              onChange={(patch) => setSettings({ ...settings, ...patch })}
            />
          )}
          <div className="form-row" style={{ marginBlock: 12 }}>
            {hasPin && (
              <label>
                {t('输入应用锁 PIN')}
                <input type="password" autoComplete="current-password" value={currentPin}
                  onChange={(event) => setCurrentPin(event.target.value)} />
              </label>
            )}
            <div className="lock-pin-field">
              <label htmlFor="privacy-pin">
                {hasPin ? t('更新应用锁 PIN') : pinRequired ? t('应用锁 PIN（必填）') : t('应用锁 PIN')}
              </label>
              <input id="privacy-pin" type="password" autoComplete="new-password" required={pinRequired}
                minLength={4} maxLength={64} disabled={busy} value={pinDraft}
                aria-describedby="privacy-pin-hint" aria-invalid={pinDraft.length > 0 && pinDraft.trim().length < 4}
                onChange={(e) => setPinDraft(e.target.value)}
                placeholder={hasPin ? t('已配置独立 PIN；输入新 PIN 可替换') : t('至少 4 位字符')}
              />
              <small id="privacy-pin-hint" aria-live="polite">
                {savePinFirst ? t('请先保存 PIN，再启用应用锁。') + ' ' : ''}
                {!hasPin && !pinDraft && state.data?.[0].hasInstanceCredential
                  ? t('留空时，使用实例访问凭据解锁。') : t('应用锁 PIN 至少需要 4 个字符。')}
              </small>
            </div>
            <button
              type="button"
              className="chip"
              disabled={busy || pinDraft.trim().length < 4 || (hasPin && !currentPin)}
              aria-disabled={writing || pinDraft.trim().length < 4 || (hasPin && !currentPin)}
              onClick={() => void saveAppLockPin()}
            >
              {t('保存 PIN')}
            </button>
            {settings.appLockEnabled === true && (hasPin || state.data?.[0].hasInstanceCredential) ? (
              <button
                type="button"
                className="chip"
                disabled={busy} aria-disabled={writing}
                onClick={() =>
                  !writing && void api.session.lock().then((session) => {
                    if (session.locked) window.dispatchEvent(new Event('hp:app-locked'));
                  }).catch((error) => setSaveMessage(errorMessage(error)))
                }
              >
                {t('立即锁定')}
              </button>
            ) : null}
          </div>
          <p>{t('应用锁触发时以毛玻璃遮罩锁定画面，不会卸载阅读或播放进度。')}</p>
          {field('ageConfirmed', '已确认18+', settings.ageConfirmed === true)}
          <div className="action-row">
            {saveButton}
            <button
              className="secondary-link"
              disabled={busy} aria-disabled={writing}
              onClick={() => !writing && void api.session.logout().catch((error) => setSaveMessage(errorMessage(error)))}
            >
              {t('退出会话')}
            </button>
          </div>
        </section>
      );
      break;

    case 'subscriptions':
      content = (
        <section className="settings-panel">
          {field('subscriptionsEnabled', '启用后台订阅检查', settings.subscriptionsEnabled !== false)}
          <RuntimeSettings settings={settings} onChange={setSettings} section="subscriptions" />
          {field('notificationsEnabled', '订阅更新通知', settings.notificationsEnabled === true)}
          <div className="action-row">
            {saveButton}
            <a className="chip" href="/subscriptions" onClick={link}>
              {t('订阅')}
            </a>
          </div>
        </section>
      );
      break;

    case 'filter':
      content = (
        <section className="settings-panel">
          <RecentChangesPanel changes={blocks} title={t('近期屏蔽更改')} className="recent-blocks"
            disabled={busy || external || unsaved.includes('filter')} label={row => row.label}
            hint={unsaved.includes('filter') ? t('请先保存或撤销本页的编辑，再解除屏蔽。') : undefined}
            undoRow={async row => {
              await row.onAction();
              return t('已解除屏蔽') + ' · ' + row.title;
            }} />
          {field('hidePreviews', '隐藏仅预览内容', settings.hidePreviews === true)}
          <label>
            {t('屏蔽词（每行一个）')}
            <textarea
              rows={4}
              value={Array.isArray(settings.blockedWords) ? settings.blockedWords.join('\n') : ''}
              onChange={(event) =>
                setSettings({
                  ...settings,
                  blockedWords: event.target.value.replace(/\r\n?/g, '\n').split('\n'),
                })
              }
            />
          </label>
          <RuntimeSettings settings={settings} onChange={setSettings} section="filter" />
          <BlockPreferences settings={settings} onChange={(patch) => setSettings({ ...settings, ...patch })} />
          {saveButton}
        </section>
      );
      break;

    case 'storage':
      content = (
        <section className="settings-panel">
          <StorageControls />
          <MaintenanceStatus />
          <PreferenceFields
            keys={['cacheLimitMb']}
            settings={settings}
            onChange={(patch) => setSettings({ ...settings, ...patch })}
          />
          {saveButton}
        </section>
      );
      break;

    case 'backup':
      content = (
        <section className="settings-panel" id="backup" tabIndex={-1}>
          <MaintenanceStatus />
          <PreferenceFields
            keys={['autoBackupHours', 'autoBackupKeep']}
            settings={settings}
            onChange={(patch) => setSettings({ ...settings, ...patch })}
          />
          {saveButton}
          <BackupControls draft={backupDraft} busy={busy} setBusy={setBusy} onImported={() => setExternal(true)} />
        </section>
      );
      break;

    case 'about':
      content = (
        <section className="settings-panel">
          <h2>HentaiPark</h2>
          <p>{t('HentaiPark · 浏览、阅读与管理来自不同站点的内容。')}</p>
          <div className="action-row" style={{ marginBottom: 16 }}>
            <a className="chip" href="/logs" onClick={link}>
              {t('运行与诊断日志')}
            </a>
            <a className="chip" href="/licenses" onClick={link}>
              {t('开源许可与声明')}
            </a>
          </div>
          <SoftwareUpdates />
          <details>
            <summary>{t('关于与诊断')}</summary>
            <pre className="diagnostics" tabIndex={0} role="region" aria-label={t('详细信息')}>
              {JSON.stringify(state.data?.[2], null, 2)}
            </pre>
          </details>
        </section>
      );
      break;
  }

  return (
    <div ref={layout} className={'settings-layout ' + (section ? 'settings-detail' : 'settings-root')}>
      <StateView loading={state.loading} error={state.error} empty={false}>
        {state.data && version !== undefined ? (
          <>
            <span role="status" className="sr-only">{savingPreference ? t('正在保存…') : ''}</span>
            {external || saveMessage ? (
              <div className="settings-feedback-region">
                {external ? (
                  <StatusMessage tone="warning" title={t('设置已在其他页面更新')}>
                    {t('当前草稿已保留，请重新读取后再保存。')}
                    <button className="chip" disabled={busy} onClick={() => void reload()}>
                      {t('加载最新设置')}
                    </button>
                  </StatusMessage>
                ) : null}
                {saveMessage ? (
                  <p className="settings-feedback" role="status">
                    {saveMessage}
                  </p>
                ) : null}
              </div>
            ) : null}
          <SettingsIndex server={state.data[0].mode === 'server'} keyGroups={settingsKeyGroups} unsaved={unsaved} section={section} active={active} settings={settings} link={link} />
            <div className="settings-section-content">
              {section ? <PageHeader title={t(titles[active])} /> : <h2 className="settings-default-title">{t(titles[active])}</h2>}
              {content}
              {active === 'network' && <InstanceNetwork session={state.data[0]} />}
              {active === 'privacy' && <InstanceAccount session={state.data[0]} />}
            </div>
          </>
        ) : null}
      </StateView>
    </div>
  );
}
