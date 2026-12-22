import { uuid } from './uuid.js';
import { useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { request } from './api.js';
import { t } from './i18n.js';
import { PreferenceFields } from './preference-fields.js';
import { usePreferences } from './preferences.js';

type ChatMessage = { id: string; text: string; author: string; time: number };
type ScheduledDanmaku = ChatMessage & { received: number; lane: number };

const TRAVEL_MS = 8000;

export function LiveChat({ source, workId }: { source: string; workId: string }) {
  const prefs = usePreferences();
  const [active, setActive] = useState(false);
  const [overlay, setOverlay] = useState(true);
  const [recent, setRecent] = useState<ScheduledDanmaku[]>([]);
  const [fsElement, setFsElement] = useState<Element | null>(() =>
    typeof document !== 'undefined' ? document.fullscreenElement : null,
  );
  const section = useRef<HTMLElement>(null);
  const layer = useRef<HTMLDivElement>(null);
  const laneFreeAt = useRef<number[]>([]);
  const area = String(prefs.settings.danmakuArea);
  const [hostTarget, setHostTarget] = useState<Element | null>(null);

  // Bind to this reader only. Quality changes can temporarily remove its surface.
  useEffect(() => {
    const owner = section.current?.closest('.live-tools')?.parentElement;
    if (!owner) return;
    const attach = () => {
      const surface = owner.querySelector('.media-surface[data-live="true"]');
      setHostTarget(!fsElement || fsElement === surface ? surface : null);
    };
    attach();
    const observer = new MutationObserver(attach);
    observer.observe(owner, { childList: true, subtree: true });
    return () => observer.disconnect();
  }, [fsElement]);

  useEffect(() => {
    const reset = () => {
      laneFreeAt.current = [];
      setRecent([]);
    };
    reset();
    if (!layer.current) return;
    const resize = new ResizeObserver(reset);
    resize.observe(layer.current);
    return () => resize.disconnect();
  }, [hostTarget, area, active, overlay, source, workId]);

  useEffect(() => {
    const onFs = () => setFsElement(document.fullscreenElement);
    document.addEventListener('fullscreenchange', onFs);
    const timer = setInterval(() => setRecent((value) => value.filter((item) => Date.now() - item.received < 8200)), 1000);
    return () => {
      document.removeEventListener('fullscreenchange', onFs);
      clearInterval(timer);
    };
  }, []);

  const [status, setStatus] = useState('idle');
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const [error, setError] = useState('');
  const scroll = useRef<HTMLDivElement>(null);
  const follow = useRef(true);

  const allocateLane = () => {
    const host = layer.current;
    if (!host || !host.clientHeight) return -1;
    const line = parseFloat(getComputedStyle(host).lineHeight);
    const count = Math.max(1, Math.floor(host.clientHeight / line));
    const now = Date.now();
    for (let lane = 0; lane < count; lane++) {
      if ((laneFreeAt.current[lane] ?? 0) > now) continue;
      // Keep one message per lane. Overflow remains available in the chat log.
      laneFreeAt.current[lane] = now + TRAVEL_MS;
      return lane;
    }
    return -1;
  };

  useEffect(() => {
    if (!active) return;
    let disposed = false;
    let chatId: string | undefined;
    let events: EventSource | undefined;
    const abort = new AbortController();
    setStatus('connecting');
    setError('');
    setMessages([]);
    const close = () => {
      events?.close();
      if (chatId) {
        const id = chatId;
        chatId = undefined;
        void request('/api/v1/live-chat/' + encodeURIComponent(id), {
          method: 'DELETE',
          body: JSON.stringify({ requestKey: uuid() }),
        }).catch(() => {});
      }
    };
    void request<{ chatId: string; eventsUrl: string }>(
      '/api/v1/live/' + encodeURIComponent(source) + '/' + encodeURIComponent(workId) + '/chat',
      { method: 'POST', body: JSON.stringify({ requestKey: uuid() }), signal: abort.signal },
    )
      .then((result) => {
        chatId = result.chatId;
        if (disposed) {
          close();
          return;
        }
        const url = new URL(result.eventsUrl, window.location.origin);
        if (
          url.origin !== window.location.origin ||
          !/^\/api\/v1\/live-chat\/[A-Za-z0-9_-]{32}\/events$/.test(url.pathname) ||
          url.search ||
          url.hash
        ) {
          throw Error(t('聊天连接地址无效。'));
        }
        events = new EventSource(url.pathname, { withCredentials: true });
        events.addEventListener('status', (event) => {
          try {
            const data = JSON.parse((event as MessageEvent).data);
            if (disposed) return;
            setStatus(data.connected === true ? 'connected' : data.state === 'closed' ? 'closed' : 'connecting');
            if (data.state === 'closed') close();
          } catch {
            setError(t('聊天状态无效，请重新连接。'));
            close();
            setStatus('closed');
          }
        });
        events.addEventListener('message', (event) => {
          try {
            const data = JSON.parse((event as MessageEvent).data) as ChatMessage;
            if (
              disposed ||
              typeof data.id !== 'string' ||
              typeof data.text !== 'string' ||
              typeof data.author !== 'string' ||
              data.text.length > 4000
            ) {
              return;
            }
            const lane = allocateLane();
            setMessages((current) => [...current, data].slice(-150));
            if (lane >= 0) setRecent((current) => [...current, { ...data, received: Date.now(), lane }].slice(-28));
          } catch {
            /* ignore */
          }
        });
        events.addEventListener('error', () => {
          if (disposed) return;
          setStatus('closed');
          setError(t('聊天连接已断开，可以重新连接。'));
          close();
        });
      })
      .catch((reason) => {
        if (!disposed) {
          setError(reason instanceof Error && !reason.message.startsWith('error.') ? t(reason.message) : t('聊天连接未能建立。'));
          setStatus('closed');
          close();
        }
      });
    return () => {
      disposed = true;
      abort.abort();
      close();
    };
  }, [source, workId, active]);

  useEffect(() => {
    if (follow.current && scroll.current) scroll.current.scrollTop = scroll.current.scrollHeight;
  }, [messages]);

  return (
    <section ref={section} className="settings-panel" aria-labelledby="live-chat-heading">
      {active && overlay && hostTarget
        ? createPortal(
            <div className="danmaku-stage" aria-hidden="true">
              <div ref={layer} className="danmaku-overlay" data-area={area}>
              {recent.map((message) => (
                <span key={message.id + ':' + message.received} dir="auto" style={{ top: message.lane * 1.6 + 'em', animationDuration: TRAVEL_MS+'ms' }}>
                  {message.text}
                </span>
              ))}
              </div>
            </div>,
            hostTarget,
          )
        : null}
      <label>
        <input type="checkbox" checked={overlay} onChange={(event) => setOverlay(event.target.checked)} />
        {t('显示弹幕')}
      </label>
      <PreferenceFields keys={['danmakuArea']} settings={prefs.settings} onChange={(patch) => void prefs.save(patch)} />
      <h2 id="live-chat-heading">{t('直播聊天')}</h2>
      <p role="status">
        {status === 'connected'
          ? t('已连接直播间聊天')
          : status === 'connecting'
            ? t('正在连接，等待直播间确认')
            : status === 'closed'
              ? t('聊天连接已关闭')
              : t('连接后展示新的公开聊天消息。')}
      </p>
      <div className="action-row">
        <button
          className="chip"
          onClick={() => {
            if (active && status === 'closed') {
              setActive(false);
              setTimeout(() => setActive(true), 0);
            } else setActive((value) => !value);
          }}
        >
          {active && status !== 'closed' ? t('停止聊天连接') : status === 'closed' ? t('重新连接聊天') : t('连接直播聊天')}
        </button>
        <button className="chip" disabled={!messages.length} onClick={() => { setMessages([]); setRecent([]); laneFreeAt.current=[]; }}>
          {t('清空显示')}
        </button>
        <label>
          <input
            type="checkbox"
            defaultChecked
            onChange={(event) => {
              follow.current = event.target.checked;
            }}
          />
          {t('自动滚动')}
        </label>
      </div>
      {error ? <p role="alert">{error}</p> : null}
      <div ref={scroll} role="log" aria-live="polite" aria-relevant="additions" style={{ maxHeight: '22rem', overflowY: 'auto', overflowWrap: 'anywhere' }}>
        {messages.length ? (
          <ol>
            {messages.map((message, index) => (
              <li key={message.id + ':' + index}>
                <strong>{message.author || t('匿名用户')}</strong>：{message.text}
              </li>
            ))}
          </ol>
        ) : (
          <p>{active ? t('尚无新的聊天消息。') : t('聊天连接尚未启动。')}</p>
        )}
      </div>
    </section>
  );
}
