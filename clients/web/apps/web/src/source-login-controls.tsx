// 站点管理与读取失败共用服务端浏览器。读取页只传服务端签发的验证标识，完成后通知原调用方重读。
// 打开、轮询及提交均绑定当前会话，取消、锁定或离页后不再接收旧会话的结果。
import { uuid } from './uuid.js';
import { useEffect, useRef, useState } from 'react';
import { AdaptiveSheet } from '@hentai-park/design-system';
import {
  // 识别过期的验证请求，提供重新读取入口。
  ApiError,
  // 通过实例 API 管理登录与验证浏览器。
  request,
  requestErrorMessage,
} from './api.js';
// 按当前界面语言呈现验证操作和错误提示。
import { t } from './i18n.js';
// 使用浏览器后退关闭验证弹窗，保留原列表。
import { useBackDismissable } from './native.js';

type Login = { loginId: string; frameUrl: string; expiresAt: number };
type LoginStatus = { url?: string; title?: string; popupCount?: number; verificationState?: string };
type Point = { x: number; y: number };
type Gesture = { login: Login; pointer: number; position: Point; move?: Point; up?: Point };

function verificationFeedback(state?: string) {
  switch (state) {
    case 'loading': return t('正在读取原站页面…');
    case 'challenge': return t('原站仍在验证，请在画面中完成操作。');
    case 'blocked': return requestErrorMessage('BLOCKED', 'FIREWALL_BLOCKED');
    case 'denied': return t('原站拒绝了此次访问。');
    case 'limited': return requestErrorMessage('RATE_LIMITED');
    case 'login': return requestErrorMessage('LOGIN_REQUIRED');
    case 'failed': return requestErrorMessage('HTTP');
    case 'pending': return t('站点验证暂未完成');
    case 'ready': return t('页面已就绪，请确认原站内容是否正常。');
    default: return '';
  }
}

/** 只接受 API 结构化错误中明确返回的凭证，普通访问失败不推断为人机验证。 */
export function verificationIdOf(error: unknown) {
  const id = (error as { details?: { verificationId?: unknown } } | null)?.details?.verificationId;
  return typeof id === 'string' && /^[\w-]{32}$/.test(id) ? id : undefined;
}

/** 原操作的参数和分页由调用方保留，弹窗只负责确认与释放浏览器。 */
export function ReadVerification({ source, error, onRetry, disabled }: {
  source: string; error: unknown; onRetry: () => void; disabled?: boolean;
}) {
  const id = verificationIdOf(error);
  if (!id) return null;
  return <SourceLoginControls key={id} source={source} verification verificationId={id}
    onCompleted={onRetry} disabled={disabled} />;
}

export function SourceLoginControls({
  source,
  onCompleted,
  verification = false,
  verificationId,
  disabled,
}: {
  source: string;
  onCompleted: () => void;
  verification?: boolean;
  verificationId?: string;
  disabled?: boolean;
}) {
  const [open, setOpen] = useState(false);
  const [expired, setExpired] = useState(false);
  const [login, setLogin] = useState<Login>();
  const [status, setStatus] = useState<LoginStatus>();
  const [frame, setFrame] = useState('');
  const [text, setText] = useState('');
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const active = useRef<Login | undefined>(undefined);
  const objectUrl = useRef('');
  const generation = useRef(0);
  const opening = useRef<AbortController | undefined>(undefined);
  const gesture = useRef<Gesture | null>(null);
  const [interacting, setInteracting] = useState(false);
  const [reconnecting, setReconnecting] = useState(false);
  const refresh = useRef<(() => void) | undefined>(undefined);
  const activeUntil = useRef(0);

  const path = (id: string) => '/api/v1/source-logins/' + encodeURIComponent(id);

  const cancel = async () => {
    opening.current?.abort();
    generation.current++;
    gesture.current = null;
    setInteracting(false);
    setBusy(false);
    setReconnecting(false);
    const current = active.current;
    active.current = undefined;
    setLogin(undefined);
    setStatus(undefined);
    setText('');
    setFrame('');
    if (objectUrl.current) {
      URL.revokeObjectURL(objectUrl.current);
      objectUrl.current = '';
    }
    if (current) {
      await request(path(current.loginId), { method: 'DELETE', keepalive: true, body: JSON.stringify({ requestKey: uuid() }) });
    }
  };

  const close = () => {
    setOpen(false);
    void cancel().catch((error) => setNotice(String(error)));
  };
  useBackDismissable(open, close);
  useEffect(() => {
    if (!open) return;
    const events = ['hp:app-locked', 'hp:session-rotated', 'hp:unauthorized', 'hp:before-navigate', 'pagehide'];
    for (const event of events) window.addEventListener(event, close);
    return () => { for (const event of events) window.removeEventListener(event, close); };
  }, [open]);

  useEffect(
    () => () => {
      opening.current?.abort();
      const current = active.current;
      gesture.current = null;
      active.current = undefined;
      generation.current++;
      if (objectUrl.current) URL.revokeObjectURL(objectUrl.current);
      if (current) {
        void request(path(current.loginId), {
          method: 'DELETE', keepalive: true,
          body: JSON.stringify({ requestKey: uuid() }),
        }).catch(() => {});
      }
    },
    [source],
  );

  useEffect(() => {
    // 完成请求会销毁远端页面，等待结果时暂停读帧，避免把正常关闭误报为验证失败。
    if (!login || busy) return;
    const abort = new AbortController();
    let reading = false, errors = 0, lastStatus = 0;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let checking = false;
    const current = () => !abort.signal.aborted && login === active.current;
    const update = async () => {
      clearTimeout(timer);
      if (reading || !current() || document.hidden) return;
      reading = true;
      const started = Date.now();
      if (!checking && started - lastStatus >= 1000) {
        checking = true;
        lastStatus = started;
        void request<LoginStatus>(path(login.loginId) + '/status', { signal: abort.signal })
          .then(stat => {
            if (!current()) return;
            setStatus(stat);
            if (stat.verificationState === 'ready') {
              setNotice(previous => previous === requestErrorMessage('CLOUDFLARE') ||
                previous === requestErrorMessage('VERIFICATION_REQUIRED') ? '' : previous);
            }
          })
          .catch(() => {}).finally(() => { checking = false; });
      }
      try {
        const response = await fetch(login.frameUrl, { credentials: 'include', cache: 'no-store', signal: abort.signal });
        if (!current()) return;
        if (response.status === 404 || response.status === 409) {
          if (verificationId) setExpired(true);
          setNotice(t(verification ? '验证请求已过期，请重新加载内容。' : '登录页面已关闭或不可用，请重新打开。'));
          void cancel().catch(() => {});
          return;
        }
        if (!response.ok || !response.headers.get('content-type')?.startsWith('image/jpeg')) {
          throw Error(t('登录页面已关闭或不可用，请重新打开。'));
        }
        const blob = await response.blob();
        if (blob.size > 2 * 1024 * 1024) throw Error(t('登录页面图像过大。'));
        if (!current()) return;
        errors = 0;
        setReconnecting(false);
        const next = URL.createObjectURL(blob);
        const previous = objectUrl.current;
        objectUrl.current = next;
        setFrame(next);
        if (previous) URL.revokeObjectURL(previous);
      } catch (error) {
        if (!current()) return;
        if (++errors < 3) setReconnecting(true);
        else {
          setNotice(error instanceof Error ? error.message : t('无法读取登录页面。'));
          void cancel().catch(() => {});
        }
      } finally {
        reading = false;
        if (current() && !document.hidden) {
          const interval = errors ? 500 * errors : gesture.current || Date.now() < activeUntil.current ? 100 : 500;
          timer = setTimeout(update, Math.max(16, interval - (Date.now() - started)));
        }
      }
    };
    refresh.current = () => {
      const held = gesture.current;
      if (held && document.hidden) held.up ??= held.move ?? held.position;
      activeUntil.current = Date.now() + 1500;
      void update();
    };
    document.addEventListener('visibilitychange', refresh.current);
    refresh.current();
    return () => {
      clearTimeout(timer);
      if (refresh.current) document.removeEventListener('visibilitychange', refresh.current);
      refresh.current = undefined;
      abort.abort();
    };
  }, [login, busy, verification, verificationId]);

  const run = async (action: () => Promise<void>) => {
    if (busy || gesture.current) return;
    setBusy(true);
    setNotice('');
    const result = action();
    const version = generation.current;
    try {
      await result;
    } catch (error) {
      if (version !== generation.current) return;
      if (error instanceof ApiError && error.code === 'VERIFICATION_EXPIRED') setExpired(true);
      setNotice(error instanceof Error ? error.message : t('网页登录操作未完成。'));
    } finally {
      if (version === generation.current) setBusy(false);
    }
  };

  const start = () =>
    run(async () => {
      if (verificationId) setOpen(true);
      setExpired(false);
      const current = ++generation.current;
      const controller = new AbortController();
      opening.current = controller;
      const result = await request<Login>(
        '/api/v1/sources/' + encodeURIComponent(source) + (verification ? '/verify-browser' : '/login-browser'),
        { method: 'POST', signal: controller.signal, body: JSON.stringify({ requestKey: uuid(), verificationId }) },
      );
      if (!/^[A-Za-z0-9_-]{32}$/.test(result.loginId) || result.frameUrl !== path(result.loginId) + '/frame') {
        throw Error(t('登录页面地址无效。'));
      }
      if (current !== generation.current) {
        await request(path(result.loginId), { method: 'DELETE' });
        return;
      }
      active.current = result;
      setLogin(result);
    });

  const control = (body: Record<string, unknown>) =>
    run(async () => {
      if (!active.current) return;
      await request(path(active.current.loginId) + '/control', { method: 'POST', body: JSON.stringify(body) });
    });

  const complete = () =>
    run(async () => {
      const current = active.current;
      if (!current) return;
      const result = await request<{ verification?: string; account: { loggedIn: boolean; configured?: boolean; verified?: boolean } }>(
        path(current.loginId) + '/complete',
        { method: 'POST', body: JSON.stringify({ requestKey: uuid() }) },
      );
      if (current !== active.current) return;
      if (verification && result?.verification !== 'completed') throw Error(t('站点验证暂未完成'));
      active.current = undefined;
      setLogin(undefined);
      setStatus(undefined);
      setText('');
      setFrame('');
      if (objectUrl.current) URL.revokeObjectURL(objectUrl.current);
      objectUrl.current = '';
      if (verificationId) {
        setOpen(false);
        onCompleted();
        return;
      }
      setNotice(
        verification
          ? t('站点验证已完成，请重新执行原来的读取操作。')
          : result.account.loggedIn
            ? t('原站账号已验证并登录。')
            : t('原站凭据已保存，站点未提供账号状态验证。'),
      );
      onCompleted();
    });

  // 按下和抬起各发送一次。移动只保留最新坐标，网络慢时不会积压过期操作。
  const sendGesture = async (item: Gesture) => {
    const post = (action: string, point: Point) => request(path(item.login.loginId) + '/control', {
      method: 'POST', body: JSON.stringify({ action, ...point }),
    });
    let releasing = false;
    try {
      await post('down', item.position);
      while (gesture.current === item && active.current === item.login) {
        if (item.up) {
          releasing = true;
          await post('up', item.up);
          break;
        }
        if (item.move) {
          const move = item.move;
          item.move = undefined;
          item.position = move;
          await post('move', move);
        }
        await new Promise(resolve => setTimeout(resolve, 24));
      }
    } catch (error) {
      if (active.current === item.login) {
        // 不重放可能已经送达的点击。仅释放指针，允许用户继续处理。
        if (!releasing) await post('up', item.position).catch(() => {});
        if (active.current === item.login) setNotice(error instanceof Error ? error.message : t('网页登录操作未完成。'));
      }
    } finally {
      if (gesture.current === item) {
        gesture.current = null;
        setInteracting(false);
        refresh.current?.();
      }
    }
  };

  const toCoords = (event: React.PointerEvent<HTMLImageElement>) => {
    const bounds = event.currentTarget.getBoundingClientRect();
    return {
      x: Math.max(0, Math.min(959, Math.round(((event.clientX - bounds.left) / bounds.width) * 960))),
      y: Math.max(0, Math.min(539, Math.round(((event.clientY - bounds.top) / bounds.height) * 540))),
    };
  };

  const actions = login && <div className="action-row">
    <button className="primary-link" disabled={busy || interacting || reconnecting || !frame} onClick={() => void complete()}>
      {t(verificationId ? '完成并重试' : verification ? '完成验证' : '完成登录并验证账号')}
    </button>
    <button className="chip" onClick={close}>
      {t(verification ? '取消验证' : '取消网页登录')}
    </button>
  </div>;
  const message = notice || (reconnecting ? t('正在重新连接原站画面…') :
    login && verification ? busy ? t('正在保存，请稍候。') : verificationFeedback(status?.verificationState) : '');
  const feedback = message && <p role="status">{message}</p>;
  const site = verification && status?.url && URL.canParse(status.url) ? new URL(status.url) : undefined;
  const controls = (
    <div className="source-login-controls">
      {busy && !login ? (
        <button className="chip" onClick={close}>
          {t('取消')}
        </button>
      ) : null}
      {!login ? (
        verificationId && expired ? (
          <button className="chip" onClick={() => { close(); onCompleted(); }}>{t('重试加载')}</button>
        ) : verificationId && busy ? <p role="status">{t('正在读取原站页面…')}</p> : (
          <button className="chip" disabled={busy} onClick={() => void start()}>
            {t(verificationId ? '重试' : verification ? '打开站点人工验证' : '打开原站登录页面')}
          </button>
        )
      ) : (
        <div>
          {!verificationId && <h3>{t(verification ? '站点人工验证' : '原站网页登录')}</h3>}
          {!verification && <p>{t('登录信息会经本实例发送给原站，登录会话会保存在本实例。')}</p>}
          {status?.url && !verificationId ? (
            <p className="muted" style={{ fontSize: 12, overflowWrap: 'anywhere' }}>
              {status.title ? `${status.title} · ` : ''}
              {status.url}
              {status.popupCount && status.popupCount > 0 ? ` · OAuth (${status.popupCount})` : ''}
            </p>
          ) : null}
          <p>
            {t(
              verification
                ? '请在下方原站页面点击或拖动完成验证。取消不会保存验证状态。'
                : '在下方原站页面点击或拖拽操作，支持第三方 OAuth 弹窗。完成后点击保存导入声明的 Cookie 与本地存储。',
            )}
          </p>
          {frame ? (
            <div className="source-login-frame" style={{ overflow: 'auto', maxWidth: '100%', maxHeight: '34rem' }}>
              <img
                src={frame}
                draggable={false}
                alt={t(verification ? '原站验证页面' : '原站受控登录页面')}
                style={{ display: 'block', width: '100%', maxWidth: 960, aspectRatio: '16 / 9', touchAction: 'none' }}
                onPointerDown={(e) => {
                  if (busy || reconnecting || gesture.current || !e.isPrimary || e.button !== 0) return;
                  e.currentTarget.setPointerCapture(e.pointerId);
                  const item = { pointer: e.pointerId, login, position: toCoords(e) };
                  gesture.current = item;
                  setInteracting(true);
                  setNotice('');
                  refresh.current?.();
                  void sendGesture(item);
                }}
                onPointerMove={(e) => {
                  const item = gesture.current;
                  if (item?.pointer === e.pointerId && !item.up) item.move = toCoords(e);
                }}
                onPointerUp={(e) => {
                  const item = gesture.current;
                  if (item?.pointer === e.pointerId) item.up = toCoords(e);
                }}
                onLostPointerCapture={(e) => {
                  const item = gesture.current;
                  if (item?.pointer === e.pointerId) item.up ??= item.move ?? item.position;
                }}
              />
            </div>
          ) : (
            <p role="status">{t('正在读取原站页面…')}</p>
          )}
          {site?.protocol === 'https:' && !site.port && (
            <p className="muted">
              <a href={site.origin + '/'} target="_blank" rel="noopener noreferrer">{t('在本机打开原站首页')}</a>
              {' '}{t('本机浏览器与实例的验证状态相互独立。')}
            </p>
          )}
          <form
            onSubmit={(event) => {
              event.preventDefault();
              const value = text;
              setText('');
              void control({ action: 'type', text: value });
            }}
          >
            <label>
              {t('输入到原站的文字')}
              <input
                type="password"
                value={text}
                maxLength={4096}
                autoComplete="off"
                disabled={busy}
                onChange={(event) => setText(event.target.value)}
              />
            </label>
            <button className="chip" disabled={busy || interacting || !text}>
              {t('发送输入')}
            </button>
          </form>
          <div className="action-row">
            {['Tab', 'Shift+Tab', 'Enter', 'Backspace', 'Escape'].map((key) => (
              <button key={key} className="chip" disabled={busy || interacting} onClick={() => void control({ action: 'key', key })}>
                {key}
              </button>
            ))}
            <button className="chip" disabled={busy || interacting} onClick={() => void control({ action: 'scroll', deltaY: -400 })}>
              {t('向上滚动')}
            </button>
            <button className="chip" disabled={busy || interacting} onClick={() => void control({ action: 'scroll', deltaY: 400 })}>
              {t('向下滚动')}
            </button>
          </div>
          {!verificationId && actions}
        </div>
      )}
      {(!verificationId || !login) && feedback}
    </div>
  );
  if (!verificationId) return controls;
  // 验证地址可能包含查询信息，标题只显示原站主机。
  const host = status?.url && URL.canParse(status.url) ? new URL(status.url).host : source;
  return <>
    <button type="button" className="chip" disabled={disabled || busy} onClick={() => void start()}>{t('去验证')}</button>
    <AdaptiveSheet open={open} title={t('站点人工验证') + ' · ' + host} onClose={close}
      footer={login && <div className="verification-actions">{feedback}{actions}</div>}>
      {controls}
    </AdaptiveSheet>
  </>;
}
