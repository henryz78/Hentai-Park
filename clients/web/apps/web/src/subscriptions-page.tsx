import { useEffect, useLayoutEffect, useRef, useState, type FormEvent, type MouseEvent } from 'react';
import { EmptyState, StatusMessage, confirmAction } from '@hentai-park/design-system';
import { allPages, api, type Source, type Subscription } from './api.js';
import { SubscriptionEventDestination, SubscriptionUpdates } from './data-controls.js';
import { pluginText, t, useLanguage } from './i18n.js';
import { NavigationIcon } from './browse-ui.js';
import { PageHeader, StateView, errorMessage, useAsync, useServerVersion } from './page-ui.js';

function subscriptionTypes(source: Source) {
  const manifest = source.manifest;
  const declaration = manifest?.updateSubscriptions as
    | { dimensions?: Array<{ key: string; label?: string; hint?: string }> }
    | undefined;
  if (!manifest || !Array.isArray(declaration?.dimensions)) return [];
  return declaration.dimensions.filter(item => typeof item?.key === 'string' && item.key.trim()).map(item => ({
    key: item.key,
    label: typeof item.label === 'string' ? pluginText(manifest, item.label) : item.key,
    hint: typeof item.hint === 'string' ? pluginText(manifest, item.hint) : '',
    tagOnly: item.key === 'filter' && item.hint === '从详情页标签菜单添加',
  }));
}

function tagKeyword(target: string): string | undefined {
  if (!target.trimStart().startsWith('{')) return;
  try {
    const value = JSON.parse(target);
    if (typeof value.keyword === 'string' && value.filters && typeof value.filters === 'object' && !Array.isArray(value.filters)) {
      return value.keyword;
    }
  } catch {
    // Incomplete edits stay in the field until corrected.
  }
}

function subscriptionTitle(item: Subscription) {
  if (item.dimension !== 'filter') return item.target;
  const keyword = tagKeyword(item.target);
  if (keyword === undefined) return item.target;
  return keyword || t('标签或作者筛选');
}

export function SubscriptionsPage({ navigate }: { navigate: (href: string, replace?: boolean) => void }) {
  const event = new URLSearchParams(location.search).get('open');
  if (event) return <SubscriptionEventDestination id={event} navigate={navigate} />;
  return <SubscriptionList navigate={navigate} />;
}

function SubscriptionList({ navigate }: { navigate: (href: string) => void }) {
  const version = useServerVersion();
  const state = useAsync(() => api.subscriptions({ limit: 200 }), [version], undefined, { cacheKey: 'subscriptions' });
  const [sourceAttempt, setSourceAttempt] = useState(0);
  const sourceState = useAsync(() => allPages(api.sources), [version, sourceAttempt], undefined, { cacheKey: 'source-catalog' });
  const [busy, setBusy] = useState(false);
  const [savingTarget, setSavingTarget] = useState(false);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');
  const [form, setForm] = useState({ source: '', dimension: '', target: '', label: '', notify: true });
  const [extra, setExtra] = useState<Subscription[]>([]);
  const [cursor, setCursor] = useState<string | null>();
  const [previous, setPrevious] = useState<Awaited<ReturnType<typeof api.subscriptions>>>();
  const [previousSources, setPreviousSources] = useState<Source[]>([]);

  useEffect(() => {
    if (state.data) setPrevious(state.data);
  }, [state.data]);
  useEffect(() => {
    if (sourceState.data) setPreviousSources(sourceState.data);
  }, [sourceState.data]);

  const snapshot = state.data ?? previous;
  const sourceSnapshot = sourceState.data ?? previousSources;
  const language = useLanguage();
  const date = (value: string | null) =>
    value ? <time dateTime={value}>{new Date(value).toLocaleString(language)}</time> : t('尚无记录');
  const interval = (value: number | null) =>
    value !== null && Number.isFinite(value) && value > 0
      ? new Intl.NumberFormat(language, { maximumFractionDigits: 3 }).format(value / 1000) + t(' 秒')
      : t('后台尚未提供');

  const sourceTypes = new Map(sourceSnapshot.map(item => [item.source, subscriptionTypes(item)]));
  const dimensionsFor = (source: string) => sourceTypes.get(source) ?? [];
  const availableSources = sourceSnapshot.filter(item =>
    item.enabled && item.installed !== false &&
    (item.manifest?.capabilities as Record<string, boolean> | undefined)?.subscriptionUpdates === true &&
    dimensionsFor(item.source).length > 0,
  );
  const firstType = (source: string) => {
    const types = dimensionsFor(source);
    return types.find(item => !item.tagOnly) ?? types[0];
  };
  const dimensions = dimensionsFor(form.source);
  const selected = dimensions.find(item => item.key === form.dimension);
  const targetHint = selected?.hint;

  useEffect(() => {
    setExtra([]);
    setCursor(snapshot?.page?.nextCursor);
  }, [snapshot]);

  // A switch updates one versioned subscription. Leave the other rows and focus intact.
  const toggle = async (item: Subscription, key: 'enabled' | 'notify') => {
    if (busy || savingTarget) return;
    setSavingTarget(true);
    setError('');
    try {
      await api.updateSubscription(item.subscriptionId, { [key]: !item[key], version: item.version });
    } catch (reason) {
      setError(errorMessage(reason));
    } finally {
      setSavingTarget(false);
    }
  };

  const run = async (action: () => Promise<unknown>) => {
    if (busy || savingTarget) return;
    setBusy(true);
    setError('');
    setMessage(t('正在提交…'));
    try {
      await action();
      setMessage(t('操作已完成'));
    } catch (reason) {
      setError(errorMessage(reason));
      setMessage('');
    } finally {
      setBusy(false);
    }
  };

  const readControl = useRef({ active: false, cancelled: false });
  const [reading, setReading] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  useEffect(
    () => () => {
      readControl.current.cancelled = true;
    },
    [],
  );

  const read = async () => {
    if (busy || savingTarget || readControl.current.active) return;
    readControl.current = { active: true, cancelled: false };
    const control = readControl.current;
    setBusy(true);
    setReading(true);
    setCancelling(false);
    setError('');
    setMessage(t('正在提交…'));
    try {
      let batch = await api.subscriptions({ limit: 1 });
      const maximum = Math.max(0, batch.unreadCount ?? 0);
      const processed = new Set<string>();
      while (!control.cancelled && processed.size < maximum) {
        const ids = (batch.unreadEventIds ?? []).slice(0, Math.min(500, maximum - processed.size));
        if (!ids.length) break;
        if (new Set(ids).size !== ids.length || ids.some((id) => processed.has(id))) throw new Error(t('操作未完成，请重试。'));
        await api.readEvents(ids);
        ids.forEach((id) => processed.add(id));
        setMessage(t('正在提交…') + ' ' + processed.size + ' / ' + maximum);
        if (!control.cancelled && processed.size < maximum) batch = await api.subscriptions({ limit: 1 });
      }
      setMessage(t(control.cancelled ? '已取消' : '操作已完成'));
    } catch (reason) {
      setError(errorMessage(reason));
      setMessage('');
    } finally {
      control.active = false;
      setBusy(false);
      setReading(false);
      setCancelling(false);
      window.dispatchEvent(new Event('hp:invalidate'));
    }
  };

  const dialog = useRef<HTMLDialogElement>(null);
  const [editing, setEditing] = useState<Subscription>();
  const [dialogError, setDialogError] = useState('');
  const trigger = useRef<HTMLElement | null>(null);

  const [showEditor, setShowEditor] = useState(false);
  const fields = useRef<HTMLDivElement>(null);
  const sourceValid = availableSources.some(item => item.source === form.source);
  const target = form.target.trim();
  const targetChanged = !editing || target !== editing.target.trim();
  const invalidTag = targetChanged && selected?.tagOnly && target.length > 0 && tagKeyword(target) === undefined;
  const unavailable = !editing && (!sourceValid || !selected);
  const loadingSources = sourceState.loading || sourceState.refreshing;
  // Server updates can refresh this list several times while a user clicks
  // Save. Keep the selected pair stable until it is actually unavailable.
  const canSubmit = !busy && target.length > 0 && !invalidTag && !unavailable && (Boolean(editing) || !sourceState.error);
  const structured = editing?.dimension === 'filter' && tagKeyword(editing.target) !== undefined;

  useLayoutEffect(() => {
    if (!showEditor) return;
    dialog.current?.showModal();
    if (fields.current) fields.current.scrollTop = 0;
  }, [showEditor]);

  useLayoutEffect(() => {
    if (dialogError) fields.current?.lastElementChild?.scrollIntoView({ block: 'nearest' });
  }, [dialogError]);

  const link = (event: MouseEvent<HTMLAnchorElement>) => {
    if (event.button === 0 && !event.ctrlKey && !event.metaKey && !event.shiftKey && !event.altKey) {
      event.preventDefault();
      navigate(event.currentTarget.getAttribute('href')!);
    }
  };

  const open = (button: HTMLButtonElement, item?: Subscription) => {
    if (savingTarget) return;
    trigger.current = button;
    setEditing(item);
    setDialogError('');
    fields.current?.querySelector('details')?.removeAttribute('open');
    const initial = availableSources.find(site => dimensionsFor(site.source).some(type => !type.tagOnly));
    const source = item?.source ?? initial?.source ?? availableSources[0]?.source ?? '';
    setForm({
      source,
      dimension: item?.dimension ?? firstType(source)?.key ?? '',
      target: item?.target ?? '',
      label: item?.label ?? '',
      notify: item?.notify ?? true,
    });
    setShowEditor(true);
  };

  const close = () => {
    dialog.current?.close();
  };

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (!canSubmit) return;
    setBusy(true);
    setDialogError('');
    try {
      if (editing) {
        await api.updateSubscription(editing.subscriptionId, {
          ...(targetChanged ? { target } : {}),
          label: form.label.trim() || null,
          notify: form.notify,
          version: editing.version,
        });
      } else {
        await api.createSubscription({
          source: form.source,
          dimension: form.dimension,
          target,
          ...(form.label.trim() ? { label: form.label.trim() } : {}),
          notify: form.notify,
          enabled: true,
        });
      }
      close();
      setMessage(t('操作已完成'));
    } catch (reason) {
      setDialogError(errorMessage(reason));
    } finally {
      setBusy(false);
    }
  };

  const targetField = (
    <label>
      {t('订阅目标')}
      <input
        autoFocus={Boolean(editing) && !structured}
        aria-label={t('订阅目标')}
        value={form.target}
        readOnly={busy}
        required
        aria-invalid={invalidTag || undefined}
        aria-describedby={[targetHint && 'subscription-target-hint', invalidTag && 'subscription-target-error'].filter(Boolean).join(' ') || undefined}
        onChange={event => setForm({ ...form, target: event.target.value })}
      />
      {targetHint && <small className="muted" id="subscription-target-hint">
        {selected?.tagOnly ? t('打开作品详情页，在标签菜单中选择“{action}”。', { action: t('订阅此标签更新') }) : targetHint}
      </small>}
    </label>
  );

  const items = [...(snapshot?.items ?? []), ...extra];
  const updates = new URLSearchParams(window.location.search).get('view') === 'updates';

  const contentHref = (item: Subscription) => {
    const caps = sourceSnapshot.find((source) => source.source === item.source)?.manifest?.capabilities as
      | Record<string, boolean>
      | undefined;
    if (item.dimension === 'posts' && caps?.subscription) {
      return '/channel/' + encodeURIComponent(item.source) + '?target=' + encodeURIComponent(item.target);
    }
    if (item.dimension === 'work' && caps?.detail) {
      return '/work/' + [item.source, item.target].map(encodeURIComponent).join('/');
    }
    return '/source/' + encodeURIComponent(item.source);
  };

  const noSources = !sourceState.loading && !sourceState.error && !availableSources.length;
  const add = availableSources.length > 0 ? (
    <button className="primary-link" disabled={busy || loadingSources || Boolean(sourceState.error)} onClick={event => open(event.currentTarget)}>
      {t('添加订阅')}
    </button>
  ) : null;

  return (
    <>
      <PageHeader title={t(updates ? '订阅更新' : '订阅')}>
        {updates ? (
          <a className="chip" href="/subscriptions" onClick={link}>
            {t('订阅')}
          </a>
        ) : items.length ? add : null}
      </PageHeader>

      {message ? <p role="status">{message}</p> : null}
      {error ? (
        <StatusMessage tone="danger" title={t('订阅操作失败')}>
          {error}
        </StatusMessage>
      ) : null}

      {updates ? (
        <>
          <div className="action-row">
            <span role="status">
              {snapshot?.unreadCount ?? 0}
              {t(' 条未读')}
            </span>
            <button className="chip" disabled={busy || !snapshot?.unreadEventIds?.length} onClick={() => void read()}>
              {t('全部标为已读')}
            </button>
            {reading ? (
              <button
                className="chip"
                disabled={cancelling}
                onClick={() => {
                  readControl.current.cancelled = true;
                  setCancelling(true);
                }}
              >
                {t(cancelling ? '正在提交…' : '取消')}
              </button>
            ) : null}
          </div>
          <SubscriptionUpdates navigate={navigate} />
        </>
      ) : (
        <>
          <div className="subscription-entry-links">
            <a href="/subscriptions?view=updates" onClick={link}>
              {t('订阅更新')}
              <span>
                {snapshot?.unreadCount ?? 0}
                {t(' 条未读')} →
              </span>
            </a>
            <details>
              <summary>{t('订阅设置')}</summary>
              <a href="/settings?section=subscriptions" onClick={link}>
                {t('订阅与通知')}
              </a>
              <p>{t('检查周期与通知由设置中的订阅分区管理。')}</p>
            </details>
          </div>
          {items.length > 0 && <p className="muted">{t('无需登录即可保存订阅；媒体访问取决于原站权限。')}</p>}
          {sourceState.error ? (
            <StatusMessage tone="danger" title={t('订阅站点读取失败')}>
              {errorMessage(sourceState.error)}
              <button className="chip" onClick={() => setSourceAttempt(n => n + 1)}>{t('重试加载')}</button>
            </StatusMessage>
          ) : null}
          {noSources && items.length > 0 ? (
            <StatusMessage title={t('暂无支持更新订阅的站点')}>
              <a href="/sources" onClick={link}>
                {t('前往站点管理')}
              </a>
            </StatusMessage>
          ) : null}
          {state.error && snapshot ? (
            <StatusMessage tone="warning" title={t('订阅列表刷新失败')}>
              {t('当前保留上次读取的检查状态。')}
              {errorMessage(state.error)}
            </StatusMessage>
          ) : null}

          <StateView loading={(state.loading && !snapshot) || (!items.length && !sourceSnapshot.length && sourceState.loading)} error={snapshot ? undefined : state.error} empty={false}>
            {!items.length && noSources ? (
              <EmptyState icon={<NavigationIcon name="/subscriptions" />} title={t('暂无支持更新订阅的站点')} detail={t('在站点管理中启用或安装站点')}
                action={<a className="primary-link" href="/sources" onClick={link}>{t('前往站点管理')}</a>} />
            ) : !items.length && add ? (
              <EmptyState icon={<NavigationIcon name="/subscriptions" />} title={t('还没有订阅')} detail={t('添加订阅后，在这里查看与管理更新。')} action={add} />
            ) : null}
            {[...new Set(items.map((item) => item.source))].map((source) => (
              <section className="subscription-group" key={source}>
                <h2>{String(sourceSnapshot.find((item) => item.source === source)?.manifest?.name ?? source)}</h2>
                <ul className="subscription-list">
                  {items
                    .filter((item) => item.source === source)
                    .map((item) => {
                      const title = subscriptionTitle(item);
                      return (
                        <li key={item.subscriptionId}>
                          <a className="subscription-target" href={contentHref(item)} onClick={link}>
                            <strong>{item.label || title}</strong>
                            <small>
                              {item.label && item.label !== title ? <>{title} · </> : null}
                              {dimensionsFor(source).find((dimension) => dimension.key === item.dimension)?.label ?? item.dimension} ·{' '}
                              {t(item.enabled ? '检查已开启' : '检查已暂停')}
                            </small>
                          </a>
                          <div className="action-row">
                            <button
                              className="chip"
                              disabled={busy || !item.enabled}
                              onClick={() => void run(() => api.checkSubscription(item.subscriptionId))}
                            >
                              {t('立即检查')}
                            </button>
                            <label className="task-switch">
                              <input type="checkbox" role="switch" checked={item.enabled} disabled={busy}
                                aria-disabled={busy || savingTarget} onChange={() => void toggle(item, 'enabled')} />
                              {t('自动检查')}
                            </label>
                            <label className="task-switch">
                              <input type="checkbox" role="switch" checked={item.notify} disabled={busy}
                                aria-disabled={busy || savingTarget} onChange={() => void toggle(item, 'notify')} />
                              {t('新内容通知')}
                            </label>
                          </div>
                          <details className="subscription-options">
                            <summary>{t('更多')}</summary>
                            <div className="action-row">
                              <button className="plain-tool" disabled={busy} onClick={event => open(event.currentTarget, item)}>
                                {t('编辑订阅')}
                              </button>
                              <a href={'/source/' + encodeURIComponent(source) + '#source-management'} onClick={link}>
                                {t('账号与站点设置')}
                              </a>
                              <button
                                className="chip danger-action"
                                disabled={busy}
                                onClick={async () => {
                                  if (await confirmAction({ title: t('删除订阅并保留更新历史？'), danger: true })) {
                                    void run(() => api.deleteSubscription(item.subscriptionId));
                                  }
                                }}
                              >
                                {t('删除')}
                              </button>
                            </div>
                            <h3>{t('订阅状态')}</h3>
                            <p>{t(item.baseline ? '已建立' : '待首次检查')}</p>
                            <p>
                              {t('最近成功：')}
                              {date(item.lastSuccess)}
                              {t(' · 下次检查：')}
                              {item.enabled ? (item.nextDue ? date(item.nextDue) : t('等待调度')) : t('已暂停')}
                            </p>
                            <p>
                              {t('检查周期：')}
                              {interval(item.intervalMs)}
                              {t(' · 最近检查：')}
                              {date(item.lastCheckedAt)}
                            </p>
                            {item.lastError ? (
                              <p role="status">
                                {t('最近错误：')}
                                {item.lastError}
                                {t(' · 连续失败：')}
                                {item.failures}
                              </p>
                            ) : null}
                          </details>
                        </li>
                      );
                    })}
                </ul>
              </section>
            ))}
            {cursor ? (
              <button
                className="chip"
                disabled={busy}
                onClick={() =>
                  void run(async () => {
                    const value = await api.subscriptions({ cursor: cursor ?? undefined, limit: 200 });
                    setExtra((rows) => [...rows, ...value.items]);
                    setCursor(value.page?.nextCursor);
                  })
                }
              >
                {t('加载更多订阅')}
              </button>
            ) : null}
          </StateView>
        </>
      )}

      <dialog
        ref={dialog}
        className="subscription-dialog"
        aria-labelledby="subscription-dialog-title"
        onCancel={(event) => {
          if (busy) event.preventDefault();
        }}
        onClose={() => {
          setShowEditor(false);
          trigger.current?.focus();
        }}
      >
        <form onChange={() => setDialogError('')} onSubmit={(event) => void submit(event)}>
          <div className="subscription-fields" ref={fields}>
            <h2 id="subscription-dialog-title">{t(editing ? '编辑订阅' : '添加订阅')}</h2>
            {editing ? (
              <p>
                {String(sourceSnapshot.find((source) => source.source === editing.source)?.manifest?.name ?? editing.source)} ·{' '}
                {dimensionsFor(editing.source).find((item) => item.key === editing.dimension)?.label ?? editing.dimension}
              </p>
            ) : (
              <>
                <label>
                  {t('订阅站点')}
                  <select
                    autoFocus
                    value={form.source}
                    disabled={busy}
                    required
                    onChange={(event) => {
                      const source = event.target.value;
                      setForm({ ...form, source, dimension: firstType(source)?.key ?? '' });
                    }}
                  >
                    {!sourceValid && <option disabled value={form.source}>{t('已失效的选项')}</option>}
                    {availableSources.map((item) => (
                      <option key={item.source} value={item.source}>
                        {String(item.manifest?.name ?? item.source)}
                      </option>
                    ))}
                  </select>
                </label>
                <label>
                  {t('订阅类型')}
                  <select value={form.dimension} disabled={busy || !sourceValid} required onChange={(event) => setForm({ ...form, dimension: event.target.value })}>
                    {!selected && <option disabled value={form.dimension}>{t('已失效的选项')}</option>}
                    {dimensions.map((item) => (
                      <option key={item.key} value={item.key}>
                        {item.label ?? item.key}
                      </option>
                    ))}
                  </select>
                </label>
              </>
            )}
            {!editing && sourceState.error ? (
              <StatusMessage tone="danger" title={t('订阅站点读取失败')}>
                <button type="button" className="chip" onClick={() => setSourceAttempt(n => n + 1)}>{t('重试加载')}</button>
              </StatusMessage>
            ) : unavailable && !loadingSources ? (
              <p role="alert">{t('站点或订阅类型已变化。已保留输入，请重新选择。')}</p>
            ) : null}
            {structured && editing ? (
              <details className="subscription-filter" key={editing.subscriptionId}>
                <summary>{subscriptionTitle(editing)} · {t('修改订阅目标')}</summary>
                {targetField}
              </details>
            ) : targetField}
            {invalidTag && <p id="subscription-target-error" role="alert">{t('订阅筛选无效')}</p>}
            <label>
              {t('备注名称（可选）')}
              <input
                value={form.label}
                autoFocus={structured}
                readOnly={busy}
                maxLength={256}
                placeholder={t('例如：每周精选')}
                onChange={(event) => setForm({ ...form, label: event.target.value })}
              />
            </label>
            <label>
              <input
                type="checkbox"
                disabled={busy}
                checked={form.notify}
                onChange={(event) => setForm({ ...form, notify: event.target.checked })}
              />
              {t('新内容通知')}
            </label>
            {dialogError ? (
              <StatusMessage tone="danger" title={t('订阅操作失败')}>
                {dialogError}
              </StatusMessage>
            ) : null}
          </div>
          <div className="action-row">
            <button type="button" className="chip" disabled={busy} onClick={close}>
              {t('取消')}
            </button>
            <button
              className="primary-link"
              disabled={!canSubmit}
            >
              {t(busy ? '正在提交…' : '保存')}
            </button>
          </div>
        </form>
      </dialog>
    </>
  );
}
