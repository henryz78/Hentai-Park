// 启动 Web 应用并订阅实例事件。验证完成由发起页面重读，避免全局刷新取消重试。
import {
  StrictMode,
  Suspense,
  lazy,
  useCallback,
  useContext,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type FormEvent,
} from 'react';
import { createRoot } from 'react-dom/client';
import { UpdateNotices } from './software-updates.js';
import { ConfirmProvider, StatusMessage, ToastHost, applySeedTheme } from '@hentai-park/design-system';
import { workIdentityKey } from '@hentai-park/domain-model';
import { progressIndex } from './progress-index.js';
import './tokens.css';
import './styles.css';
import './controls.css';
import './desktop.css';
import './search-box.css';
import './refactor-ux.css';
import './mobile-browse.css';
import './interaction.css';
import appIcon from './app-icon.png';
import { allPages, api, request, subscribeEvents, type DomainEvent, type Session } from './api.js';
import {
  AppNavigate,
  CategoryCatalog,
  CollectionCatalog,
  type LibraryCategory,
  SettingsRoot,
  KeepAliveView,
  SourceCatalog,
  SourceNames,
  currentRoute,
  navigateClick,
  routes,
  settingsSectionTitles,
  type Route,
} from './app/app-context.js';
import { TabChangesContext, useTabChanges } from './shared/tab-changes.js';
import { AppLockGate, AppLocked } from './app-lock.js';
import { forgetLastSearch } from './shared/recent-search.js';
import { clearBrowseSessions, handleBrowseSessionEvent } from './browse-session-cache.js';
import { NavigationIcon, categoryLabels, domainHref, domainOrder } from './browse-ui.js';
import { configureCoverCache } from './cover-image.js';
import { DesktopBack, DesktopScrollTop } from './desktop-navigation.js';
import { languageNames, pluginText, setLanguage, t, useLanguage } from './i18n.js';
import {
  consumeBackDismissForNavigation,
  downloadKey,
  recordInternalPush,
  resolveThemePreference,
  setThemeMode,
  sharedStateStore,
  usePageLifecycle,
  useScrollRestoration,
  useSharedState,
  useThemeMode,
} from './native.js';
import { RecoveryPage, PageLoading, errorMessage, useAsync, useServerVersion } from './page-ui.js';
import { DiscoverPage } from './pages/discover-page.js';
import { CommentLinkDestination } from './content-controls.js';
import { PreferenceSettingsContext as PreferenceContext, PreferencesProvider, usePreferences } from './preferences.js';

/* Route-level React.lazy code splitting for secondary/heavy views */
const OfflinePage = lazy(() => import('./pages/reader-page.js').then((m) => ({ default: m.OfflinePage })));
const DownloadsPage = lazy(() => import('./pages/downloads-page.js').then((m) => ({ default: m.DownloadsPage })));
const LibraryPage = lazy(() => import('./pages/library-page.js').then((m) => ({ default: m.LibraryPage })));
const SettingsPage = lazy(() => import('./settings-page.js').then((m) => ({ default: m.SettingsPage })));
const SearchPage = lazy(() => import('./pages/search-page.js').then((m) => ({ default: m.SearchPage })));
const ReverseSearch = lazy(() => import('./pages/search-page.js').then((m) => ({ default: m.ReverseSearch })));
const SourcePage = lazy(() => import('./pages/source-page.js').then((m) => ({ default: m.SourcePage })));
const SourcesPage = lazy(() => import('./pages/source-page.js').then((m) => ({ default: m.SourcesPage })));
const WorkPage = lazy(() => import('./pages/work-page.js').then((m) => ({ default: m.WorkPage })));
const ReaderPage = lazy(() => import('./pages/reader-page.js').then((m) => ({ default: m.ReaderPage })));
const AlbumPage = lazy(() => import('./pages/album-page.js').then((m) => ({ default: m.AlbumPage })));
const RankingsPage = lazy(() => import('./rankings.js').then((m) => ({ default: m.RankingsPage })));
const SubscriptionsPage = lazy(() => import('./subscriptions-page.js').then((m) => ({ default: m.SubscriptionsPage })));
const ChannelPage = lazy(() => import('./extended-pages.js').then((m) => ({ default: m.ChannelPage })));
const GameDownloadRecovery = lazy(() => import('./extended-pages.js').then((m) => ({ default: m.GameDownloadRecovery })));
const PostPage = lazy(() => import('./extended-pages.js').then((m) => ({ default: m.PostPage })));
const TavernLibraryPage = lazy(() => import('./extended-pages.js').then((m) => ({ default: m.TavernLibraryPage })));
const LogsPage = lazy(() => import('./pages/logs-and-licenses.js').then((m) => ({ default: m.LogsPage })));
const LicensesPage = lazy(() => import('./pages/logs-and-licenses.js').then((m) => ({ default: m.LicensesPage })));

function SessionGate() {
  useLanguage();
  const [session, setSession] = useState<Session>();
  const [error, setError] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [token, setToken] = useState('');
  const [username, setUsername] = useState('');
  const [ageConfirmed, setAgeConfirmed] = useState<boolean>();
  const [initialSettings, setInitialSettings] = useState<Record<string, unknown>>();
  const [check, setCheck] = useState(0);

  useEffect(() => {
    const recheck = () => setCheck((value) => value + 1);
    window.addEventListener('hp:recheck-session', recheck);
    return () => window.removeEventListener('hp:recheck-session', recheck);
  }, []);

  useEffect(() => {
    if (!session?.authenticated) {
      setAgeConfirmed(undefined);
      setInitialSettings(undefined);
      return;
    }
    if (session.locked) return;
    let live = true;
    void api
      .settings()
      .then(async (value) => {
        await setLanguage(String(value.settings.language ?? ''));
        if (live) {
          const mode = resolveThemePreference(value.settings.theme);
          document.documentElement.dataset.theme = mode;
          setThemeMode(mode);
          applySeedTheme(value.settings.seedColor as number | string | undefined, mode);
          setInitialSettings(value.settings);
          setAgeConfirmed(value.settings.ageConfirmed === true);
        }
      })
      .catch((reason) => {
        if (live && session.locked !== true) setError(errorMessage(reason));
      });
    return () => {
      live = false;
    };
  }, [session?.authenticated, session?.locked, check]);

  const priorSession = useRef<string | undefined>(undefined);
  useEffect(() => {
    if (!session) return;
    if (!session.authenticated || (priorSession.current && priorSession.current !== session.sessionId)) {
      clearBrowseSessions();
      forgetLastSearch();
    }
    priorSession.current = session.sessionId;
  }, [session?.sessionId, session?.authenticated]);

  const refresh = useCallback(() => {
    setError(undefined);
    void api.session
      .get()
      .then(setSession)
      .catch((reason) => setError(errorMessage(reason)));
  }, []);

  useEffect(refresh, [refresh]);

  useEffect(() => {
    const expire = () => {
      setToken('');
      setUsername('');
      setSession(value => value ? { ...value, authenticated: false, username: undefined } : undefined);
      if (session?.mode === 'server') refresh();
    };
    window.addEventListener('hp:unauthorized', expire);
    window.addEventListener('hp:retry-read', refresh);
    return () => {
      window.removeEventListener('hp:unauthorized', expire);
      window.removeEventListener('hp:retry-read', refresh);
    };
  }, [refresh, session?.mode]);

  const login = async (event: FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setError(undefined);
    try {
      const value = await api.session.login(token, session?.hasAccount ? username.trim() : undefined);
      setToken('');
      setSession(value);
    } catch (reason) {
      setError(errorMessage(reason));
    } finally {
      setBusy(false);
    }
  };

  if (session?.authenticated && session.locked === true) {
    return (
      <AppLockGate initialLocked onUnlock={refresh}>
        <div style={{ minHeight: '100dvh' }} />
      </AppLockGate>
    );
  }
  if (session?.authenticated && ageConfirmed === true && initialSettings &&
      initialSettings.onboardingCompleted !== true && initialSettings.onboarded !== true) {
    return (
      <WebOnboarding
        initial={initialSettings}
        session={session}
        onComplete={() => setInitialSettings((value) => ({ ...value, onboardingCompleted: true }))}
      />
    );
  }
  if (session?.authenticated && ageConfirmed === true) {
    return (
      <PreferencesProvider key={session.sessionId}>
        <AppLockGate initialLocked={session.locked === true}>
          <App mode={session.mode} />
        </AppLockGate>
      </PreferencesProvider>
    );
  }
  if (session?.authenticated) {
    return (
      <main className="session-gate">
        <section className="session-panel">
          <div className="session-brand">
            <img src={appIcon} alt="" />
            <strong>HentaiPark</strong>
          </div>
          <h1>{ageConfirmed === false ? t('年龄与隐私确认') : t('正在读取实例设置')}</h1>
          <p>{t('本实例包含仅供成年人浏览的内容。收藏、进度与后台任务由整个单用户实例共享；图片反搜上传仅用于本次查询。')}</p>
          {ageConfirmed === false ? (
            <button
              className="primary-link"
              disabled={busy}
              onClick={() => {
                setBusy(true);
                void api
                  .updateSettings({ ageConfirmed: true })
                  .then(() => setAgeConfirmed(true))
                  .catch((reason) => setError(errorMessage(reason)))
                  .finally(() => setBusy(false));
              }}
            >
              {t('我已满18岁并继续')}
            </button>
          ) : null}
          {error ? (
            <StatusMessage tone="danger" title={t('读取或确认失败')}>
              {error}
              <button className="chip" onClick={() => { setError(undefined); setCheck(value => value + 1); }}>
                {t('重试')}
              </button>
            </StatusMessage>
          ) : null}
        </section>
      </main>
    );
  }
  return (
    <main className="session-gate">
      <section className="session-panel">
        <div className="session-brand">
          <img src={appIcon} alt="" />
          <strong>HentaiPark</strong>
        </div>
        <h1>{session ? t('登录实例') : t('正在连接实例')}</h1>
        <p>{t('当前页面地址会保留，认证后继续。')}</p>
        {!session ? <p className="session-help">{t('请确认实例已启动且当前地址可访问。')}</p> : null}
        {session ? (
          <form onSubmit={(e) => void login(e)}>
            {session.hasAccount && <label>{t('用户名')}
              <input autoComplete="username" required maxLength={64} value={username}
                onChange={event => setUsername(event.target.value)} />
            </label>}
            <label>
              {session.hasAccount ? t('密码') : t('实例访问凭据')}
              <input
                type="password"
                value={token}
                onChange={(event) => setToken(event.target.value)}
                autoComplete="current-password"
                required={session.mode === 'server'}
              />
            </label>
            <button className="primary-link" disabled={busy} type="submit">
              {busy ? t('正在登录') : t('登录')}
            </button>
          </form>
        ) : null}
        {error ? (
          <StatusMessage tone="danger" title={t('连接或认证失败')}>
            {error}
            {!session && <button className="chip" onClick={refresh}>{t('重试')}</button>}
          </StatusMessage>
        ) : null}
      </section>
    </main>
  );
}

function WebOnboarding({ initial, session, onComplete }: { initial: Record<string, unknown>; session: Session; onComplete: () => void }) {
  const [step, setStep] = useState<'privacy' | 'interests'>('privacy');
  const heading = useRef<HTMLHeadingElement>(null);
  useLayoutEffect(() => {
    heading.current?.focus({ preventScroll: true });
  }, [step]);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<{ message: string; categories: string[] } | null>(null);
  const [blur, setBlur] = useState(initial.coverBlur === true);
  const [lock, setLock] = useState(initial.appLockEnabled === true);
  const [hasPin, setHasPin] = useState(Boolean(session.hasPin));
  const [pin, setPin] = useState('');
  const [pinError, setPinError] = useState('');
  const showPin = lock && !hasPin;
  const needsPin = showPin && (!session.hasInstanceCredential || pin.length > 0);
  const shortPin = needsPin && pin.trim().length < 4;
  const [categories, setCategories] = useState<string[]>(() => {
    const saved = initial.homeCategories;
    const selected = Array.isArray(saved) ? domainOrder.filter((key) => saved.includes(key)) : [];
    return selected.length ? selected : [...domainOrder];
  });

  const continuePrivacy = async () => {
    if (busy || shortPin) return;
    if (needsPin) {
      setBusy(true);
      try {
        await api.session.setAppLockPin(pin.trim());
        setHasPin(true);
        setPin('');
      } catch (reason) {
        setPinError(errorMessage(reason));
        return;
      } finally {
        setBusy(false);
      }
    }
    setPinError('');
    setStep('interests');
  };

  const finish = async (nextCategories: string[]) => {
    setBusy(true);
    setFailure(null);
    try {
      await api.updateSettings({
        coverBlur: blur,
        appLockEnabled: lock,
        homeCategories: nextCategories,
        onboardingCompleted: true,
      });
      onComplete();
    } catch (reason) {
      setFailure({ message: errorMessage(reason), categories: nextCategories });
    } finally {
      setBusy(false);
    }
  };

  return (
    <main className="session-gate">
      <section className="session-panel onboarding-panel">
        <div className="onboarding-body" key={step}>
          <div className="session-brand">
            <img src={appIcon} alt="" />
            <strong>HentaiPark</strong>
          </div>
          <nav className="onboarding-steps" aria-label={t('设置分组')}>
            <span aria-current={step === 'privacy' ? 'step' : undefined}>{t('隐私与安全')}</span>
            <span aria-current={step === 'interests' ? 'step' : undefined}>{t('首页内容')}</span>
          </nav>
          <h1 ref={heading} tabIndex={-1}>{step === 'privacy' ? t('隐私与安全') : t('首页内容')}</h1>
          {step === 'privacy' ? (
            <>
              <p>{t('之后可在设置中修改封面和应用锁偏好。')}</p>
              <label className="settings-toggle">
                <span>{t('模糊封面')}</span>
                <input type="checkbox" role="switch" checked={blur} disabled={busy} onChange={(event) => setBlur(event.target.checked)} />
              </label>
              <label className="settings-toggle">
                <span>{t('启用应用锁')}</span>
                <input type="checkbox" role="switch" checked={lock} disabled={busy} onChange={(event) => {
                  setLock(event.target.checked);
                  setPinError('');
                  setPin('');
                }} />
              </label>
              {showPin && (
                <div className="lock-pin-field">
                  <label htmlFor="setup-pin">{session.hasInstanceCredential ? t('设置应用锁 PIN（推荐）') : t('应用锁 PIN（必填）')}</label>
                  <input id="setup-pin" type="password" autoComplete="new-password" required={!session.hasInstanceCredential}
                    minLength={4} maxLength={64} aria-describedby="setup-pin-hint"
                    aria-invalid={pin.length > 0 && shortPin}
                    placeholder={t('至少 4 位字符')} value={pin} disabled={busy}
                    onChange={(event) => { setPin(event.target.value); setPinError(''); }} />
                  <small id="setup-pin-hint" aria-live="polite">
                    {session.hasInstanceCredential && !pin ? t('留空时，使用实例访问凭据解锁。') : t('应用锁 PIN 至少需要 4 个字符。')}
                  </small>
                </div>
              )}
            </>
          ) : (
            <>
              <p>{t('选择后会用于发现页的默认内容分类；也可以跳过。')}</p>
              <div className="onboarding-selection">
                <button type="button" className="chip" disabled={busy} onClick={() => {
                  setFailure(null);
                  setCategories(categories.length === domainOrder.length ? [] : [...domainOrder]);
                }}>
                  {categories.length === domainOrder.length ? t('取消全选') : t('全选')}
                </button>
                <span role="status">{t('已选 {count}', { count: categories.length })}</span>
              </div>
              <div className="multi-pill-group">
                {domainOrder.map((category) => {
                  const checked = categories.includes(category);
                  return (
                    <button
                      key={category}
                      type="button"
                      className={`chip ${checked ? 'active' : ''}`}
                      aria-pressed={checked}
                      disabled={busy}
                      onClick={() => {
                        setFailure(null);
                        setCategories((current) =>
                          current.includes(category) ? current.filter((item) => item !== category) : [...current, category]
                        );
                      }}
                    >
                      {checked && <span aria-hidden="true">✓ </span>}{t(categoryLabels[category] ?? category)}
                    </button>
                  );
                })}
              </div>
            </>
          )}
        </div>
        <footer className="onboarding-footer">
          {pinError && <StatusMessage tone="danger" title={t('操作未完成，请重试。')}>{pinError}</StatusMessage>}
          {failure ? (
            <StatusMessage tone="danger" title={t('操作未完成，请重试。')}>
              {failure.message}
              <button className="chip" disabled={busy} onClick={() => void finish(failure.categories)}>
                {t('重试')}
              </button>
            </StatusMessage>
          ) : null}
          <div className="action-row">
            {step === 'privacy' ? (
              <button className="primary-link" disabled={busy || shortPin} onClick={() => void continuePrivacy()}>
                {t('继续')}
              </button>
            ) : (
              <>
                <button className="chip" disabled={busy} onClick={() => { setFailure(null); setStep('privacy'); }}>
                  {t('上一步')}
                </button>
                <button className="chip" disabled={busy} onClick={() => void finish([])}>
                  {t('跳过')}
                </button>
                <button className="primary-link" disabled={busy || categories.length === 0}
                  onClick={() => void finish(categories.length === domainOrder.length ? [] : categories)}>
                  {busy ? t('正在保存') : t('完成')}
                </button>
              </>
            )}
          </div>
        </footer>
      </section>
    </main>
  );
}

function BrowserProgress() {
  const [stage, setStage] = useState('');
  useEffect(() => {
    const update = (event: Event) => setStage((event as CustomEvent).detail ?? '');
    window.addEventListener('hp:browser-progress', update);
    return () => window.removeEventListener('hp:browser-progress', update);
  }, []);
  const label = stage === 'challenge' ? t('正在自动处理人机验证')
    : stage === 'confirmation' ? t('正在处理站点确认') : stage === 'resuming' ? t('正在重新请求内容') : '';
  return label ? <div className="browser-progress chip" role="status">{label}</div> : null;
}

function App({ mode: _mode }: { mode: Session['mode'] }) {
  const locked = useContext(AppLocked);
  const language = useLanguage();
  const preferences = usePreferences();
  const sourceNameVersion = useServerVersion(['plugin.installed','account.updated','sync.required']);
  const sourceNameState = useAsync(() => allPages(api.sources), [], undefined, { refreshKey: sourceNameVersion });
  const sourceNames = useMemo(
    () =>
      Object.fromEntries(
        (sourceNameState.data ?? []).map((item) => [
          item.source,
          pluginText(item.manifest ?? {}, String(item.manifest?.name ?? item.source)),
        ]),
      ),
    [sourceNameState.data, language],
  );
  const [categoryAttempt, setCategoryAttempt] = useState(0);
  const categoryVersion = useServerVersion(['collection.changed', 'backup.restored', 'sync.required']);
  // The shelf and collection buttons share one paginated read, independent of download failures.
  const collection = useAsync(
    signal => allPages(params => api.library(params, signal), signal),
    [], undefined, { refreshKey: categoryVersion },
  );
  useEffect(() => {
    if (!collection.data) return;
    sharedStateStore.setState({
      collections: Object.fromEntries(collection.data.map(item => [workIdentityKey({source: item.source, id: item.workId}), item])),
      collectionsReady: true,
    }, false);
  }, [collection.data]);
  const categories = useAsync(
    (signal) => request<{ items: LibraryCategory[] }>('/api/v1/categories', { signal }),
    [], undefined, { refreshKey: categoryVersion + categoryAttempt },
  );
  const retryCategories = useCallback(() => setCategoryAttempt((value) => value + 1), []);
  const categoryCatalog = useMemo(() => {
    const items = categories.data?.items ?? [];
    return {
      items,
      names: Object.fromEntries(items.map(({ id, name }) => [id, name])),
      loading: categories.loading,
      error: categories.error,
      retry: retryCategories,
    };
  }, [categories.data, categories.loading, categories.error, retryCategories]);

  const [location, setLocation] = useState(currentRoute());
  const shared = useSharedState();
  const theme = useThemeMode();
  const themePreference = useRef<unknown>(preferences.settings.theme);
  themePreference.current = preferences.settings.theme;
  const [mobileOpen, setMobileOpen] = useState(false);
  const [readingCollapsed, setReadingCollapsed] = useState(true);
  const [navigationCollapsed, setNavigationCollapsed] = useState(() => {
    try {
      const saved = localStorage.getItem('hp:desktop-navigation-collapsed');
      return saved === null ? matchMedia('(max-height: 540px)').matches : saved === 'true';
    } catch {
      return false;
    }
  });

  const setTheme = (next: 'light' | 'dark') => {
    const previous = theme;
    setThemeMode(next);
    void api
      .updateSettings({ theme: next })
      .then((result) => setThemeMode(resolveThemePreference(result.settings.theme)))
      .catch((error) => {
        setThemeMode(previous);
        window.dispatchEvent(new CustomEvent('hp:sync-error', { detail: errorMessage(error) }));
      });
  };

  const toggleNavigation = () =>
    setNavigationCollapsed((previous) => {
      const next = !previous;
      try {
        localStorage.setItem('hp:desktop-navigation-collapsed', String(next));
      } catch {
        /* ignore */
      }
      return next;
    });

  const [syncError, setSyncError] = useState('');
  const [notice, setNotice] = useState('');
  const browserNotice = useRef('');

  useEffect(() => {
    if (!notice || notice === browserNotice.current || shared.incognito || !shared.notificationsEnabled) return;
    browserNotice.current = notice;
    // Never request permission from a background event.  A user who already
    // granted browser notifications receives only a generic message, so work
    // titles and source names cannot leak to a lock screen.
    if (typeof Notification === 'undefined' || Notification.permission !== 'granted') return;
    try { new Notification('HentaiPark', { body: t('订阅有新内容'), tag: 'hentai-park-subscriptions' }); } catch { /* browser denied the optional API */ }
  }, [notice, shared.incognito, shared.notificationsEnabled]);

  useEffect(() => {
    const handler = (event: Event) => setSyncError(String((event as CustomEvent).detail ?? t('同步失败')));
    window.addEventListener('hp:sync-error', handler);
    return () => window.removeEventListener('hp:sync-error', handler);
  }, []);

  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && mobileOpen) {
        setMobileOpen(false);
        document.getElementById('navigation-toggle')?.focus();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [mobileOpen]);

  useEffect(() => {
    if (!mobileOpen) return;
    const drawer = document.getElementById('mobile-navigation');
    drawer?.querySelector<HTMLButtonElement>('.nav-close')?.focus({ preventScroll: true });
    if (drawer) drawer.scrollTop = 0;
    const wide = matchMedia('(min-width: 840px)');
    const dismiss = () => setMobileOpen(false);
    wide.addEventListener('change', dismiss);
    return () => wide.removeEventListener('change', dismiss);
  }, [mobileOpen]);

  const currentPath = location.split('?')[0]!.split('#')[0]!;
  const browsePage = /^\/(discover)?$/.test(currentPath)
    ? 'home'
    : currentPath === '/sites' ? 'domain' : /^\/(domain|source|work|post)\//.exec(currentPath)?.[1];
  const isConsuming = /^\/(?:read|watch|offline)\//.test(currentPath);
  const sidebarCollapsed = isConsuming ? readingCollapsed : navigationCollapsed;
  const isKeepAliveRoot =
    currentPath === '/' ||
    currentPath === '/discover' ||
    currentPath === '/library' ||
    currentPath === '/downloads' ||
    currentPath === '/settings';

  useScrollRestoration(location, shared.incognito, !isConsuming && !isKeepAliveRoot);
  usePageLifecycle(
    useCallback((visible: boolean) => window.dispatchEvent(new CustomEvent('hp:page-visibility', { detail: { visible } })), []),
  );

  useEffect(() => {
    const onPop = () => setLocation(currentRoute());
    window.addEventListener('popstate', onPop);
    return () => window.removeEventListener('popstate', onPop);
  }, []);

  useLayoutEffect(() => {
    const root = document.documentElement;
    root.dataset.themeChanging = 'true';
    root.dataset.theme = theme;
    root.dataset.coverBlur = String(shared.coverBlur);
    applySeedTheme(
      preferences.settings.seedColor as number | string | undefined,
      theme,
      isConsuming ? '#080b10' : undefined,
    );
    let secondFrame = 0;
    const firstFrame = requestAnimationFrame(() => {
      secondFrame = requestAnimationFrame(() => {
        delete root.dataset.themeChanging;
      });
    });
    return () => {
      cancelAnimationFrame(firstFrame);
      if (secondFrame) cancelAnimationFrame(secondFrame);
      delete root.dataset.themeChanging;
    };
  }, [theme, shared.coverBlur, preferences.settings.seedColor, isConsuming]);

  useEffect(() => {
    let live = true;
    let generation = 0;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let running = false;
    const pending = new Set<string>();
    const openedAt = Date.now();
    const refresh = async (types: string[] = ['sync.required']) => {
      for (const type of types) pending.add(type);
      if (running || !pending.size) return;
      const batch = new Set(pending);
      pending.clear();
      // Unknown events, cursor gaps, imports and migrations must still reconcile the complete snapshot.
      const full = [...batch].some(type => ![
        'download.statusChanged', 'collection.changed', 'settings.changed', 'subscription.updated',
        'subscription.contentSeen', 'chapter.progressed',
      ].includes(type));
      running = true;
      const id = ++generation;
      const historyChanged = full || batch.has('chapter.progressed');
      const completeProgress = historyChanged ? progressIndex.beginSnapshot() : undefined;
      try {
        const historyRead = historyChanged ? allPages(api.history) : undefined;
        progressIndex.shareRead(historyRead);
        const [history, downloads, settings] = await Promise.all([
          historyRead,
          full || batch.has('download.statusChanged') ? allPages(api.downloads) : undefined,
          full || batch.has('settings.changed') ? api.settings() : undefined,
        ]);
        if (!live) return;
        if (id !== generation) {
          for (const type of batch) pending.add(type);
          return;
        }
        completeProgress?.(history);
        if (settings) {
          void setLanguage(String(settings.settings.language ?? '')).catch((error) => setSyncError(errorMessage(error)));
          configureCoverCache(Number(settings.settings.cacheLimitMb ?? 1024));
          setThemeMode(resolveThemePreference(settings.settings.theme));
        }
        if (downloads || settings) {
          sharedStateStore.setState({
            ...(downloads && {
              downloads: Object.fromEntries(downloads.map(item => {
                const key = downloadKey(item);
                return [key, {key, status: item.status, updatedAt: Date.parse(item.updatedAt ?? '') || 0}];
              })),
            }),
            ...(settings && {
              incognito: settings.settings.incognito === true,
              notificationsEnabled: settings.settings.notificationsEnabled === true,
              blockedWords: Array.isArray(settings.settings.blockedWords)
                ? settings.settings.blockedWords.filter((x): x is string => typeof x === 'string') : [],
              coverBlur: settings.settings.coverBlur === true,
            }),
          }, false);
        }
        if (full) setSyncError('');
      } catch (error) {
        if (live) progressIndex.shareRead(undefined);
        if (live) window.dispatchEvent(new CustomEvent('hp:sync-error', { detail: errorMessage(error) }));
      } finally {
        completeProgress?.();
        running = false;
        if (pending.size && live && !timer) void refresh([]);
      }
    };

    const colorScheme = matchMedia('(prefers-color-scheme: dark)');
    const themeChanged = () => {
      if (themePreference.current === 'system') setThemeMode(resolveThemePreference('system'));
    };
    colorScheme.addEventListener('change', themeChanged);
    window.addEventListener('languagechange', themeChanged);

    const changedTypes = new Set<string>();
    const seenCollections = new Set<string>();
    const schedule = (event?: Event | { eventType: string; eventId?: string; payload?: Record<string, unknown> }) => {
      const change = event && 'eventType' in event ? event : undefined;
      if (change?.eventType === 'collection.changed' && change.eventId) {
        // The SSE message can arrive before or after the HTTP acknowledgement.
        if (seenCollections.has(change.eventId)) return;
        seenCollections.add(change.eventId);
        if (seenCollections.size > 512) seenCollections.delete(seenCollections.values().next().value!);
      }
      // History deletion is published by the collection manager, with no position to merge.
      const evtType = change?.eventType === 'collection.changed' && change.payload?.operation === '/api/v1/history'
        ? 'chapter.progressed' : change?.eventType ?? 'sync.required';
      if (evtType === 'download.telemetry') return;
      progressIndex.shareRead(undefined);
      changedTypes.add(evtType);
      generation++;
      if (timer) clearTimeout(timer);
      timer = setTimeout(() => {
        timer = undefined;
        const eventTypes = [...changedTypes];
        changedTypes.clear();
        window.dispatchEvent(new CustomEvent('hp:server-update', {
          detail: {eventTypes: eventTypes.map(type => type === 'settings.changed' ? 'account.updated' : type)},
        }));
        void refresh(eventTypes);
      }, 140);
    };

    const invalidateBrowse = () => clearBrowseSessions();
    window.addEventListener('hp:invalidate', invalidateBrowse);

    const committed = (event: Event) => {
      const detail = (event as CustomEvent<{ path?: string; keys?: unknown; event?: DomainEvent }>).detail;
      if (detail?.event && progressIndex.accept(detail.event)) return;
      const visualSettings = ['theme', 'seedColor', 'language', 'desktopScale'];
      if (
        detail?.path === '/api/v1/settings' &&
        Array.isArray(detail.keys) &&
        detail.keys.length > 0 &&
        detail.keys.every((key) => typeof key === 'string' && visualSettings.includes(key))
      ) {
        return;
      }
      schedule(detail?.event ?? event);
    };

    window.addEventListener('hp:committed', committed);
    window.addEventListener('hp:invalidate', schedule);
    void refresh();
    const stop = subscribeEvents((event) => {
      // 手动验证由原页面重读失败的那一项，保留各页已有的列表、分页和其他站点结果。
      if (event.eventType === 'account.updated' && event.payload?.operation === 'sources.verify-browser') return;
      if (progressIndex.accept(event)) return;
      if (event.eventType === 'download.statusChanged' && typeof event.payload?.completedCount === 'number' &&
          !event.payload.status && typeof event.payload.taskId === 'string') {
        window.dispatchEvent(new CustomEvent('hp:download-telemetry', {detail: event.payload}));
        return;
      }
      handleBrowseSessionEvent(event);
      if (
        event.eventType === 'subscription.updated' &&
        event.payload?.contentId &&
        event.payload?.notify !== false &&
        Date.parse(event.createdAt ?? '') >= openedAt &&
        sharedStateStore.getSnapshot().notificationsEnabled
      ) {
        setNotice(t('订阅有新内容'));
      }
      if (event.eventType === 'collection.changed' && event.payload?.migration) schedule();
      else if (event.eventType === 'account.updated' && Array.isArray(event.payload?.keys)) schedule({eventType:'settings.changed'});
      else schedule(event);
    });

    return () => {
      live = false;
      colorScheme.removeEventListener('change', themeChanged);
      window.removeEventListener('languagechange', themeChanged);
      window.removeEventListener('hp:invalidate', invalidateBrowse);
      if (timer) clearTimeout(timer);
      stop();
      window.removeEventListener('hp:committed', committed);
      window.removeEventListener('hp:invalidate', schedule);
    };
  }, []);

  const rootDestinations = useRef<Record<string, string>>({});
  if (
    currentPath === '/discover' ||
    currentPath === '/' ||
    currentPath.startsWith('/domain/') ||
    (currentPath === '/subscriptions' && new URLSearchParams(window.location.search).get('view') !== 'updates')
  ) {
    rootDestinations.current['/discover'] = location;
  }
  if (currentPath === '/library' || currentPath === '/downloads') {
    rootDestinations.current[currentPath] = location;
  }

  const previousPath = useRef(window.location.pathname);
  useEffect(() => {
    const path = location.split('?')[0]!.split('#')[0]!;
    if (previousPath.current !== path) {
      previousPath.current = path;
      // An already mounted settings index focuses its search field during layout.
      if (path === '/settings' && document.activeElement?.matches('.settings-search')) return;
      if (!location.includes('#')) document.getElementById('page-content')?.focus({ preventScroll: true });
    }
  }, [location]);

  // Keep the full private search in React only. Back/forward and reload open a blank search.
  const privateSearch = shared.incognito === true || preferences.settings.incognito === true;
  const { changes, epoch } = useTabChanges(privateSearch, locked);
  useLayoutEffect(() => {
    if (!privateSearch) return;
    const state = window.history.state ?? {};
    const params = new URLSearchParams(window.location.search);
    if (window.location.pathname === '/search' && window.location.search &&
        (params.get('mode') !== 'reverse' || params.has('q'))) {
      window.history.replaceState({}, '', '/search');
      setLocation('/search');
    } else if (typeof state.hpFrom === 'string' && state.hpFrom.startsWith('/search?')) {
      window.history.replaceState({...state, hpFrom:'/search'}, '');
    }
  }, [privateSearch, location]);
  useEffect(() => {
    const clear = () => {
      if (privateSearch && window.location.pathname === '/search') setLocation('/search');
    };
    window.addEventListener('pagehide',clear);
    window.addEventListener('hp:app-locked',clear);
    return () => {
      window.removeEventListener('pagehide',clear);
      window.removeEventListener('hp:app-locked',clear);
    };
  }, [privateSearch]);
  const navigate = useCallback((to: string, replace = false) => {
    const internal = to;
    const query = privateSearch && to.startsWith('/search?') ? new URLSearchParams(to.slice(8)) : null;
    const search = query && (query.get('mode') !== 'reverse' || query.has('q'));
    if (to === currentRoute() && !(privateSearch && to === '/search')) {
      setMobileOpen(false);
      document.getElementById('navigation-toggle')?.focus({ preventScroll: true });
      return;
    }
    if (search) to = '/search';
    if (!window.dispatchEvent(new CustomEvent('hp:before-navigate', { cancelable: true }))) return;
    if (consumeBackDismissForNavigation(replace)) {
      // 弹层已经占了一次历史记录。进入目标后，后退应直接抵达打开弹层的页面。
      window.history.replaceState({ hpFrom: currentRoute() }, '', to);
    } else if (replace) {
      const previous = window.history.state?.hpFrom;
      const path = to.split(/[?#]/, 1)[0]!;
      const samePath = path === window.location.pathname;
      const sameSeries = path.startsWith('/watch/') && path.slice(0, path.lastIndexOf('/')) ===
        window.location.pathname.slice(0, window.location.pathname.lastIndexOf('/'));
      window.history.replaceState((samePath || sameSeries) && previous ? { hpFrom: previous } : {}, '', to);
    } else {
      recordInternalPush();
      window.history.pushState({ hpFrom: currentRoute() }, '', to);
    }
    setLocation(internal);
    setMobileOpen(false);
  }, [privateSearch]);

  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.defaultPrevented || locked || document.querySelector('dialog:modal')) return;
      const target = event.target as HTMLElement | null;
      const editable =
        target instanceof HTMLInputElement ||
        target instanceof HTMLTextAreaElement ||
        target instanceof HTMLSelectElement ||
        target?.isContentEditable === true;
      const isCtrlK = (event.ctrlKey || event.metaKey) && !event.altKey && event.key.toLowerCase() === 'k';
      const isSlash = event.key === '/' && !event.ctrlKey && !event.metaKey && !event.altKey && !editable;
      if (!isCtrlK && !isSlash) return;
      if (isConsuming) return;
      event.preventDefault();
      const input = Array.from(document.querySelectorAll<HTMLInputElement>(
        '#page-content input[type="search"], #page-content .search-box input',
      )).find(element => !element.disabled && element.getClientRects().length > 0);
      if (input) {
        input.focus();
        input.select();
      } else if (window.location.pathname !== '/search') {
        navigate('/search');
        if (window.location.pathname === '/search') {
          window.history.replaceState({ ...window.history.state, focusSearch: true }, '');
        }
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [isConsuming, locked, navigate]);

  const active = window.location.pathname.startsWith('/offline/')
    ? '/downloads'
    : window.location.pathname.startsWith('/search')
      ? '/search'
      : routes.find((route) => window.location.pathname.startsWith(route.path))?.path ?? '/discover';

  const rootNavigation =
    /^\/(?:discover|domain(?:\/[^/?#]+)?|library|downloads|settings)?(?:[?#]|$)/.test(location) &&
    !(window.location.pathname === '/settings' && new URLSearchParams(window.location.search).has('section'));

  return (
    <AppNavigate.Provider value={navigate}>
      <PreferenceContext.Provider value={preferences.settings}>
        <SourceCatalog.Provider value={sourceNameState}>
          <SourceNames.Provider value={sourceNames}>
            <CategoryCatalog.Provider value={categoryCatalog}>
            <CollectionCatalog.Provider value={collection}>
            <TabChangesContext.Provider value={changes}>
            <div
              data-navigation-collapsed={sidebarCollapsed}
              data-browse={browsePage}
              className={'app-shell' + (rootNavigation ? ' has-root-navigation' : '') + (isConsuming ? ' is-consuming' : '')}
            >
              <a className="skip-link" tabIndex={0} href="#page-content">{t('跳到页面内容')}</a>
              {mobileOpen && <div className="nav-scrim" aria-hidden="true" onClick={() => {
                setMobileOpen(false);
                document.getElementById('navigation-toggle')?.focus();
              }} />}
              <aside
                onBlur={(event) => {
                  if (mobileOpen && event.relatedTarget instanceof Node && !event.currentTarget.contains(event.relatedTarget)) {
                    setMobileOpen(false);
                  }
                }}
                id="mobile-navigation"
                className={'sidebar ' + (mobileOpen ? 'mobile-open' : '')}
                aria-label={t('主导航')}
              >
                {mobileOpen ? (
                  <button
                    className="chip nav-close" aria-label={t('关闭导航')}
                    onClick={() => {
                      setMobileOpen(false);
                      document.getElementById('navigation-toggle')?.focus();
                    }}
                  >
                    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" aria-hidden="true"><path d="m6 6 12 12M18 6 6 18"/></svg>
                  </button>
                ) : null}
                <a className="brand" href="/discover" onClick={(event) => navigateClick(event, navigate, '/discover')}>
                  <span className="brand-mark">
                    <img src={appIcon} alt="" />
                  </span>
                  <span className="brand-copy">
                    <strong>HentaiPark</strong>
                  </span>
                </a>
                <nav>
                  {[
                    { label: '主导航', paths: ['/discover', '/library', '/downloads', '/settings'] },
                    { label: '更多', paths: ['/search', '/tavern', '/sites', '/history', '/subscriptions', '/sources'] },
                  ].map((group) => (
                    <section className="navigation-group" key={group.label}>
                      <span className="nav-heading">{t(group.label)}</span>
                      {group.paths.map((path) => {
                        const route = routes.find((item) => item.path === path)!;
                        return <NavLink key={path} route={route} active={active === path} navigate={navigate} />;
                      })}
                    </section>
                  ))}
                </nav>
                <div className="sidebar-footer desktop-preferences">
                  <div className="desktop-theme-options" role="group" aria-label={t('主题')}>
                    {(['light', 'dark'] as const).map((optionTheme) => (
                      <button
                        key={optionTheme}
                        type="button"
                        aria-pressed={theme === optionTheme}
                        onClick={() => setTheme(optionTheme)}
                      >
                        {t(optionTheme === 'light' ? '浅色' : '深色')}
                      </button>
                    ))}
                  </div>
                  <a
                    className="desktop-language"
                    title={t('界面语言')}
                    href="/settings?section=appearance"
                    onClick={(event) => navigateClick(event, navigate, '/settings?section=appearance')}
                  >
                    {languageNames[language]}
                    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" aria-hidden="true">
                      <path d="m9 5 7 7-7 7" />
                    </svg>
                  </a>
                </div>
              </aside>

              <div className="main-column">
                <header className="topbar">
                  <button
                    type="button"
                    className="desktop-navigation-toggle"
                    aria-controls="mobile-navigation"
                    aria-expanded={!sidebarCollapsed}
                    aria-label={t(sidebarCollapsed ? '展开' : '收起') + ' ' + t('主导航')}
                    title={t(sidebarCollapsed ? '展开' : '收起') + ' ' + t('主导航')}
                    onClick={isConsuming ? () => setReadingCollapsed((value) => !value) : toggleNavigation}
                  >
                    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" aria-hidden="true">
                      <rect x="3" y="4" width="18" height="16" rx="2" />
                      <path d="M9 4v16" />
                      <path d={sidebarCollapsed ? 'm13 9 3 3-3 3' : 'm16 9-3 3 3 3'} />
                    </svg>
                  </button>
                  <button
                    id="navigation-toggle"
                    className="mobile-menu"
                    type="button"
                    aria-label={mobileOpen ? t('关闭导航') : t('打开导航')}
                    aria-expanded={mobileOpen}
                    aria-controls="mobile-navigation"
                    onClick={() => setMobileOpen(!mobileOpen)}
                  >
                    <svg width="20" height="20" viewBox="0 0 24 24" stroke="currentColor" strokeWidth="1.6" aria-hidden="true">
                      <path d="M4 6h16M4 12h16M4 18h16" />
                    </svg>
                  </button>
                  <LocationTrail location={location} navigate={navigate} incognito={shared.incognito} />
                  <div className="top-actions">
                    {active !== '/discover' && active !== '/search' ? (
                      <a
                        className="workspace-search"
                        href="/search"
                        onClick={(event) => navigateClick(event, navigate, '/search')}
                        aria-label={t('全局搜索')}
                      >
                        <NavigationIcon name="/search" />
                        <span>{t('搜索')}</span>
                      </a>
                    ) : null}
                    <GlobalStatus syncError={syncError} navigate={navigate} />
                    <a
                      className="chip top-preference"
                      href="/settings?section=appearance"
                      onClick={(event) => navigateClick(event, navigate, '/settings?section=appearance')}
                    >
                      {languageNames[language]}
                    </a>
                    <button
                      className="icon-button top-preference"
                      aria-label={t('切换主题')}
                      onClick={() => setTheme(theme === 'light' ? 'dark' : 'light')}
                    >
                      {theme === 'light' ? t('深色') : t('浅色')}
                    </button>
                    <a
                      className="avatar top-preference"
                      aria-label={t('打开设置')}
                      href="/settings"
                      onClick={(event) => navigateClick(event, navigate, '/settings')}
                    >
                      {t('设置')}
                    </a>
                  </div>
                </header>

                <main id="main-content" className="content">
                  {syncError || collection.error ? (
                    <StatusMessage tone="danger" title={t('状态同步失败')}>
                      {syncError || errorMessage(collection.error)}
                      <button className="chip" onClick={() => window.dispatchEvent(new Event('hp:invalidate'))}>
                        {t('重试同步')}
                      </button>
                    </StatusMessage>
                  ) : null}
                  {notice && shared.notificationsEnabled ? (
                    <StatusMessage title={notice}>
                      <a href="/subscriptions?view=updates" onClick={(event) => navigateClick(event, navigate, '/subscriptions?view=updates')}>
                        {t('查看订阅更新')}
                      </a>
                      <button className="chip" onClick={() => setNotice('')}>
                        {t('关闭通知')}
                      </button>
                    </StatusMessage>
                  ) : null}
                  <div id="page-content" tabIndex={-1}>
                    <DesktopBack location={location} navigate={navigate} />
                    <RouterSwitch location={location} navigate={navigate} incognito={shared.incognito} />
                    <DesktopScrollTop location={location} />
                    <BrowserProgress />
                  </div>
                </main>
              </div>
              {rootNavigation ? (
                <MobileNav
                  destinations={rootDestinations.current}
                  active={active === '/subscriptions' ? '/discover' : active}
                  navigate={navigate}
                />
              ) : null}
            </div>
            </TabChangesContext.Provider>
            </CollectionCatalog.Provider>
            </CategoryCatalog.Provider>
          </SourceNames.Provider>
        </SourceCatalog.Provider>
        {!locked && !privateSearch && <UpdateNotices navigate={navigate} plugins={preferences.settings.autoSourceUpdates !== false ? sourceNameState.data : undefined} />}
        {!locked && <ToastHost key={String(privateSearch) + ':' + epoch} />}
      </PreferenceContext.Provider>
    </AppNavigate.Provider>
  );
}

function LocationTrail({
  location,
  navigate,
  incognito,
}: {
  location: string;
  navigate: (url: string) => void;
  incognito?: boolean;
}) {
  const path = location.split('?')[0]!.split('#')[0]!;
  const parts = path.split('/');
  const nested = ['source', 'work', 'read', 'watch', 'channel', 'post', 'album'].includes(parts[1] ?? '');
  const source = nested ? decodeURIComponent(parts[2] ?? '') : '';
  const state = useAsync(() => (source ? api.source(source) : Promise.resolve(undefined)), [source]);
  const category = parts[1] === 'domain' ? decodeURIComponent(parts[2] ?? '') : String(state.data?.manifest?.category ?? '');
  const settingsSection = path === '/settings' ? new URLSearchParams(location.split('?')[1] ?? '').get('section') : null;
  const settingsTitle =
    settingsSection && Object.hasOwn(settingsSectionTitles, settingsSection)
      ? settingsSectionTitles[settingsSection as keyof typeof settingsSectionTitles]
      : undefined;
  const label =
    settingsTitle ??
    routes.find((route) => route.path === path)?.label ??
    (
      {
        domain: categoryLabels[category] ?? category,
        source: String(state.data?.manifest?.name ?? source),
        work: '作品详情',
        read: '阅读',
        watch: '播放',
        rankings: '榜单',
        channel: '频道',
        post: '帖子',
        album: '相册',
        tavern: '酒馆',
        offline: '离线内容',
        sites: '全部站点',
        history: '历史',
        'reverse-search': '图片反搜',
        logs: '诊断日志',
        licenses: '开源许可',
        'game-download': '下载',
        'open-comment': '打开原站',
      } as Record<string, string>
    )[parts[1] ?? ''] ??
    '页面不存在';
  const currentTitle = t(path === '/' ? '发现' : label);
  useEffect(() => {
    document.title = incognito ? 'HentaiPark' : `${currentTitle} · HentaiPark`;
  }, [currentTitle, incognito]);
  const link = (href: string, text: string) => (
    <a href={href} onClick={(event) => navigateClick(event, navigate, href)}>
      {t(text)}
    </a>
  );
  return (
    <nav className="breadcrumbs" aria-label={t('当前位置')}>
      {path !== '/discover' && path !== '/' ? (
        <span className="breadcrumb-parent">
          {link('/discover', '发现')}
          <span aria-hidden="true">/</span>
        </span>
      ) : null}
      {settingsTitle ? (
        <span className="breadcrumb-parent">
          {link('/settings', '设置')}
          <span aria-hidden="true">/</span>
        </span>
      ) : null}
      {nested && category ? (
        <span className="breadcrumb-parent">
          {link(domainHref(category), categoryLabels[category] ?? category)}
          <span aria-hidden="true">/</span>
        </span>
      ) : null}
      {source && parts[1] !== 'source' ? (
        <span className="breadcrumb-parent">
          {link('/source/' + encodeURIComponent(source), String(state.data?.manifest?.name ?? source))}
          <span aria-hidden="true">/</span>
        </span>
      ) : null}
      <strong aria-current="page">{t(path === '/' ? '发现' : label)}</strong>
    </nav>
  );
}

function ConnectionNotice() {
  const [online, setOnline] = useState(navigator.onLine);
  useEffect(() => {
    const update = () => {
      setOnline(navigator.onLine);
      if (navigator.onLine) window.dispatchEvent(new Event('hp:retry-read'));
    };
    window.addEventListener('online', update);
    window.addEventListener('offline', update);
    return () => {
      window.removeEventListener('online', update);
      window.removeEventListener('offline', update);
    };
  }, []);
  return online ? null : <aside className="instance-status" role="status">
    {t('浏览器离线。已载入的页面可以查看，读取实例文件和保存更改需要重新连接。')}
  </aside>;
}

function GlobalStatus({ syncError, navigate }: { syncError: string; navigate: (to: string) => void }) {
  const shared = useSharedState();
  const subVersion = useServerVersion(['subscription.updated', 'subscription.contentSeen', 'backup.restored']);
  const updates = useAsync(() => api.subscriptions({ limit: 1 }), [], undefined, { refreshKey: subVersion });
  const unread = Number(updates.data?.unreadCount ?? 0);
  const pending = Object.values(shared.downloads).filter((task) => !['completed', 'cancelled'].includes(task.status)).length;
  return (
    <>
      {unread > 0 ? (
        <a
          className="chip"
          href="/subscriptions?view=updates"
          onClick={(event) => navigateClick(event, navigate, '/subscriptions?view=updates')}
        >
          {t('更新')} {unread}
        </a>
      ) : null}
      {pending > 0 ? (
        <a className="chip" href="/downloads" onClick={(event) => navigateClick(event, navigate, '/downloads')}>
          {t('下载')} {pending}
        </a>
      ) : null}
      {navigator.onLine && syncError ? (
        <span className="instance-status" role="status">
          {t('同步异常')}
        </span>
      ) : null}
    </>
  );
}

function NavLink({ route, active, navigate }: { route: Route; active: boolean; navigate: (to: string) => void }) {
  const href = route.href ?? route.path;
  return (
    <a
      href={href}
      className={'nav-link ' + (active ? 'active' : '')}
      title={t(route.label)}
      aria-current={active ? 'page' : undefined}
      onClick={(event) => navigateClick(event, navigate, href)}
    >
      <span aria-hidden="true" className="nav-icon">
        <NavigationIcon name={route.path} />
      </span>
      <span className="nav-label">{t(route.label)}</span>
    </a>
  );
}

function MobileNav({
  active,
  navigate,
  destinations,
}: {
  active: string;
  navigate: (to: string) => void;
  destinations: Record<string, string>;
}) {
  return (
    <nav className="mobile-nav" aria-label={t('移动端导航')}>
      {[
        { path: '/discover', label: '发现' },
        { path: '/library', label: '收藏' },
        { path: '/downloads', label: '下载' },
        { path: '/settings', label: '设置' },
      ].map((route) => (
        <NavLink
          key={route.path}
          route={{ ...route, href: destinations[route.path] ?? route.path }}
          active={active === route.path}
          navigate={navigate}
        />
      ))}
    </nav>
  );
}

function RouterSwitch({
  location,
  navigate,
  incognito,
}: {
  location: string;
  navigate: (to: string, replace?: boolean) => void;
  incognito?: boolean;
}) {
  const [path, search] = location.split('#')[0]!.split('?');
  const params = new URLSearchParams(search?.split('#')[0]);
  const query = params.get('q') ?? '';

  const isDiscoverRoot = path === '/' || path === '/discover';
  const isLibraryRoot = path === '/library';
  const isDownloadsRoot = path === '/downloads';
  const isSettingsRoot = path === '/settings';

  const [mountedRoots, setMountedRoots] = useState(() => ({
    discover: isDiscoverRoot,
    library: isLibraryRoot,
    downloads: isDownloadsRoot,
    settings: isSettingsRoot,
  }));

  useEffect(() => {
    setMountedRoots((prev) => ({
      discover: prev.discover || isDiscoverRoot,
      library: prev.library || isLibraryRoot,
      downloads: prev.downloads || isDownloadsRoot,
      settings: prev.settings || isSettingsRoot,
    }));
  }, [isDiscoverRoot, isLibraryRoot, isDownloadsRoot, isSettingsRoot]);

  const isAnyRoot = isDiscoverRoot || isLibraryRoot || isDownloadsRoot || isSettingsRoot;

  return (
    <>
      {mountedRoots.discover ? (
        <KeepAliveView active={isDiscoverRoot} storageKey="/discover" incognito={incognito}>
          <DiscoverPage navigate={navigate} />
        </KeepAliveView>
      ) : null}
      {mountedRoots.library ? (
        <KeepAliveView active={isLibraryRoot} storageKey="/library" incognito={incognito}>
          <Suspense fallback={<PageLoading />}>
            <LibraryPage
              navigate={navigate}
              view={params.get('view') === 'recent' ? 'recent' : 'favorites'}
              category={params.get('category') ?? ''}
            />
          </Suspense>
        </KeepAliveView>
      ) : null}
      {mountedRoots.downloads ? (
        <KeepAliveView active={isDownloadsRoot} storageKey="/downloads" incognito={incognito}>
          <Suspense fallback={<PageLoading />}>
            <DownloadsPage active={isDownloadsRoot} navigate={navigate} />
          </Suspense>
        </KeepAliveView>
      ) : null}
      {mountedRoots.settings ? (
        <SettingsRoot active={isSettingsRoot} section={params.get('section')} incognito={incognito}>
          <Suspense fallback={<PageLoading />}>
            <SettingsPage navigate={navigate} />
          </Suspense>
        </SettingsRoot>
      ) : null}

      {!isAnyRoot ? (
        <Suspense fallback={<PageLoading />}>
          {path === '/open-comment' ? (
            <CommentLinkDestination />
          ) : path === '/game-download' ? (
            <GameDownloadRecovery />
          ) : path === '/sites' ? (
            <DiscoverPage sitesOnly navigate={navigate} />
          ) : path === '/history' ? (
            <LibraryPage view={params.get('mode') === 'continue' ? 'continue' : 'history'} category="" navigate={navigate} />
          ) : path.startsWith('/domain/') ? (
            <DiscoverPage key={path} category={decodeURIComponent(path.split('/')[2] ?? '')} navigate={navigate} />
          ) : path === '/rankings' ? (
            <RankingsPage search={search ?? ''} navigate={navigate} />
          ) : path === '/reverse-search' || (path === '/search' && params.get('mode') === 'reverse') ? (
            <ReverseSearch standalone navigate={navigate} />
          ) : path === '/search' ? (
            <SearchPage
              key={incognito ? location : 'search'}
              search={search ?? ''}
              selection={JSON.stringify({
                sources: params.getAll('sources'),
                mediaKind: params.get('mediaKind') ?? undefined,
                category: params.get('category') ?? undefined,
              })}
              initialKeywords={params.get('keywords') ?? ''}
              initialFilters={params.get('filters') ?? ''}
              initialQuery={query}
              initialScope={params.get('scope') ?? 'all'}
              initialSource={params.get('source') ?? ''}
              initialCursor={params.get('cursor') ?? ''}
              initialLimit={Number(params.get('limit') ?? '24')}
              navigate={navigate}
            />
          ) : path.startsWith('/album/') ? (
            <AlbumPage key={path + '?' + (search ?? '')} source={decodeURIComponent(path.split('/')[2] ?? '')} search={search ?? ''} navigate={navigate} />
          ) : path === '/sources' ? (
            <SourcesPage navigate={navigate} />
          ) : path.startsWith('/source/') ? (
            <SourcePage
              key={decodeURIComponent(path.split('/')[2] ?? '')}
              source={decodeURIComponent(path.split('/')[2] ?? '')}
              navigate={navigate}
              renderEmbeddedReader={(parts, active) => (
                <ReaderPage key={JSON.stringify(parts)} active={active} embedded mode="watch" parts={parts} navigate={navigate} />
              )}
            />
          ) : path.startsWith('/work/') ? (
            <WorkPage
              key={path}
              parts={path.split('/').slice(2)}
              directory={params.get('directory') ?? undefined}
              requestedChapter={params.get('chapter') ?? undefined}
              navigate={navigate}
              renderArticleReader={(parts) => <ReaderPage key={parts.join(':')} mode="read" parts={parts} navigate={navigate} embedded />}
            />
          ) : path.startsWith('/read/') || path.startsWith('/watch/') ? (
            <ReaderPage
              key={JSON.stringify([path.startsWith('/watch/') ? path.slice(0, path.lastIndexOf('/')) : path, params.get('page')])}
              requestedPage={Number(params.get('page'))}
              mode={path.startsWith('/watch/') ? 'watch' : 'read'}
              parts={path.split('/').slice(2)}
              navigate={navigate}
            />
          ) : path === '/subscriptions' ? (
            <SubscriptionsPage navigate={navigate} />
          ) : path.startsWith('/channel/') ? (
            <ChannelPage
              source={decodeURIComponent(path.split('/')[2] ?? '')}
              target={params.get('target') ?? undefined}
              kind={params.get('kind') ?? undefined}
              navigate={navigate}
            />
          ) : path.startsWith('/post/') ? (
            <PostPage source={decodeURIComponent(path.split('/')[2] ?? '')} workId={decodeURIComponent(path.split('/')[3] ?? '')} />
          ) : path === '/tavern' ? (
            <TavernLibraryPage />
          ) : path.startsWith('/offline/') ? (
            <OfflinePage navigate={navigate} taskId={decodeURIComponent(path.slice('/offline/'.length))} />
          ) : path === '/logs' ? (
            <LogsPage navigate={navigate} />
          ) : path === '/licenses' ? (
            <LicensesPage navigate={navigate} />
          ) : (
            <RecoveryPage title={'404 · ' + t('页面不存在')} detail={t('请检查链接，或返回发现继续浏览。')}>
              <a className="primary-link" href="/discover" onClick={(event) => navigateClick(event, navigate, '/discover')}>
                {t('返回发现')}
              </a>
            </RecoveryPage>
          )}
        </Suspense>
      ) : null}
    </>
  );
}

if (
  typeof navigator !== 'undefined' &&
  'serviceWorker' in navigator &&
  !((import.meta as ImportMeta & { env?: { DEV?: boolean } }).env?.DEV)
) {
  window.addEventListener('load', () => {
    void navigator.serviceWorker.register('/sw.js').catch(() => {});
  });
}

void setLanguage('').catch(() => setLanguage('zh-Hans')).then(() => {
  createRoot(document.getElementById('root')!).render(
    <StrictMode>
      <ConfirmProvider translate={t}>
        <ConnectionNotice />
        <SessionGate />
      </ConfirmProvider>
    </StrictMode>,
  );
});
