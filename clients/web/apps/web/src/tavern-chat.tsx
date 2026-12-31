import { uuid } from './uuid.js';
import { memo, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { confirmAction, showToast } from '@hentai-park/design-system';
import { api, request, ApiError } from './api.js';
import { t, useLanguage } from './i18n.js';
import { TavernMessages } from './tavern-messages.js';
import { TavernComposer, type ComposerHandle } from './tavern-composer.js';
// 读取实例的无痕状态，切换模式时销毁临时会话。
import { useBackDismissable, useSharedState } from './native.js';
import { TavernConnectionEditor, type TavernConnection } from './tavern-connections.js';
import { TavernLoreTranslations } from './worldbook-controls.js';

type ReplyVariant = {role:'assistant'; content:string; name?:string; status?:string};
const maxReplyVariants=8;
type Message = {
  role: string;
  content: string;
  name?: string;
  status?: string;
  alternatives?: ReplyVariant[];
};
type Settings = {
  userName: string;
  persona: string;
  memory?: string;
  notes?:string;
  tags?:string;
  speakerId?:string;
  castIds?:string[];
  title?:string;
  parentId?:string;
  worldbookIds: string[];
  contextTokens: number;
  maxTokens: number;
  temperature: number;
};
type Conversation = { conversationId?: string; version?: number; messages?: Message[]; settings?: Settings };
type Result = {
  role: string;
  content: string;
  inspection?: Array<{role:string;content:string}>;
  matchedEntries: number;
  unsupportedEntries: number;
  trimmedHistory: boolean;
  finishReason?: string;
};

const field = { flexDirection: 'column' as const, alignItems: 'stretch', gap: 8, width: '100%', maxWidth: '36rem', minWidth: 0 };
const textAreaStyle = {
  width: '100%',
  minWidth: 0,
  minHeight: 100,
  padding: 12,
  font: 'inherit',
  color: 'inherit',
  background: 'transparent',
  border: '1px solid var(--control-input-border, #737b88)',
  borderRadius: 12,
};
const defaults: Settings = { userName: 'User', persona: '', worldbookIds: [], contextTokens: 32768, maxTokens: 1024, temperature: 0.8 };
const comparableSettings = (value: Partial<Settings> = {}) => ({
  ...defaults, memory: '', notes: '', tags: '', speakerId: '', title: '', parentId: '', castIds: [], ...value,
});
const API_BASE = (((import.meta as ImportMeta & { env?: Record<string, string> }).env?.VITE_API_BASE_URL) ?? '').replace(/\/$/, '');
const stableStringify = (value: unknown): string => JSON.stringify(value, (_key, item) => {
  if (!item || typeof item !== 'object' || Array.isArray(item)) return item;
  return Object.fromEntries(Object.entries(item as Record<string, unknown>).sort(([a], [b]) => a.localeCompare(b)));
});

/** Safe lightweight Markdown/RP formatter (no dangerouslySetInnerHTML, zero XSS risk). */
function renderSafeRpMessage(raw: string): ReactNode {
  const blocks = raw.split(/(```[\s\S]*?```)/g);
  return blocks.map((block, bIdx) => {
    if (block.startsWith('```') && block.endsWith('```')) {
      const inner = block.slice(3, -3).replace(/^[a-zA-Z0-9_-]+\n/, '');
      return (
        <pre key={bIdx} className="diagnostics" style={{ padding: 10, borderRadius: 10, background: 'var(--control-surface)' }}>
          <code>{inner}</code>
        </pre>
      );
    }
    const tokens = block.split(/(`[^`\n]+`|\*\*[^*\n]+\*\*|\*[^*\n]+\*|"[^"\n]+"|「[^」\n]+」|“[^”\n]+”)/g);
    return (
      <span key={bIdx} style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>
        {tokens.map((tok, tIdx) => {
          if (tok.startsWith('`') && tok.endsWith('`')) return <code key={tIdx}>{tok.slice(1, -1)}</code>;
          if (tok.startsWith('**') && tok.endsWith('**')) return <strong key={tIdx}>{tok.slice(2, -2)}</strong>;
          if (tok.startsWith('*') && tok.endsWith('*')) {
            return (
              <em key={tIdx} style={{ opacity: 0.82 }}>
                {tok.slice(1, -1)}
              </em>
            );
          }
          if (
            (tok.startsWith('"') && tok.endsWith('"')) ||
            (tok.startsWith('「') && tok.endsWith('」')) ||
            (tok.startsWith('“') && tok.endsWith('”'))
          ) {
            return (
              <span key={tIdx} style={{ color: 'var(--control-accent)', fontWeight: 500 }}>
                {tok}
              </span>
            );
          }
          return tok;
        })}
      </span>
    );
  });
}

async function generate(path: string, body: unknown, signal: AbortSignal, onDelta: (text: string) => void): Promise<Result> {
  const csrf = document.cookie
    .split(';')
    .map((value) => value.trim())
    .find((value) => value.startsWith('hp_csrf='))
    ?.slice(8);
  const headers: Record<string, string> = {
    'content-type': 'application/json',
    accept: 'text/event-stream',
    'x-request-id': uuid(),
  };
  if (csrf) headers['x-csrf-token'] = csrf;
  const response = await fetch(API_BASE + path, {
    method: 'POST',
    credentials: 'include',
    headers,
    body: JSON.stringify(body),
    signal,
  });
  if (!response.ok) {
    if (response.status === 423) window.dispatchEvent(new Event('hp:app-locked'));
    else if (response.status === 401) window.dispatchEvent(new Event('hp:unauthorized'));
    throw Error(t('生成请求失败（') + response.status + '）');
  }
  if (!response.body || !/text\/event-stream/.test(response.headers.get('content-type') ?? '')) {
    throw Error(t('模型返回格式无效。'));
  }
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let pending = '';
  let result: Result | undefined;
  try {
    for (;;) {
      const next = await reader.read();
      if (next.done) break;
      pending += decoder.decode(next.value, { stream: true });
      if (pending.length > 1024 * 1024) throw Error(t('模型返回超过单次事件限制。'));
      let end: number;
      while ((end = pending.indexOf('\n\n')) >= 0) {
        const block = pending.slice(0, end);
        pending = pending.slice(end + 2);
        const data = block
          .split('\n')
          .filter((line) => line.startsWith('data:'))
          .map((line) => line.slice(5).trimStart())
          .join('\n');
        if (!data) continue;
        const event = JSON.parse(data);
        if (event.type === 'delta' && typeof event.content === 'string') onDelta(event.content);
        else if (event.type === 'done') result = event as Result;
        else if (event.type === 'error') {
          throw Error(
            event.code === 'CONTEXT_TOO_LARGE'
              ? t('上下文预算不足，请缩短资料、减少历史或调整预算。')
              : event.code === 'CANCELLED'
                ? t('生成已取消。')
                : t('模型回复未完成：') + String(event.code),
          );
        }
      }
    }
    if (!result) throw Error(t('回复流提前中断。'));
    return result;
  } finally {
    await reader.cancel().catch(() => {});
  }
}

const MessageText = memo(function MessageText({text}: {text: string}) {
  return <div style={{ marginTop: 6 }}>{renderSafeRpMessage(text)}</div>;
});

type ChatProps = {
  assetId: string;
  initialGreeting: string;
  name?: string;
  greetings?: string[];
  avatar?: string;
};

export function TavernChat(props: ChatProps) {
  const { incognito } = useSharedState();
  const [saved, setSaved] = useState<{assetId:string; value:Conversation}>();
  if (incognito === undefined) return null;
  // 只保留普通模式已选中的会话。切换时让 React 卸载输入框、流式请求及所有内存草稿。
  const conversation = !incognito && saved?.assetId === props.assetId ? saved.value : {};
  return <ChatSession key={JSON.stringify([props.assetId, incognito])} {...props}
    privateSession={incognito} conversation={conversation}
    setConversation={(value) => { if (!incognito) setSaved({assetId:props.assetId, value}); }} />;
}

function ChatSession({
  assetId, initialGreeting, name = '', greetings = [], avatar, privateSession, conversation, setConversation,
}: ChatProps & {
  privateSession: boolean;
  conversation: Conversation;
  setConversation: (value:Conversation) => void;
}) {
  const [rows, setRows] = useState<Message[]>(conversation.messages ?? (initialGreeting ? [{ role: 'assistant', content: initialGreeting }] : []));
  const [suggestedMemory,setSuggestedMemory]=useState('');
  const [inspection,setInspection]=useState<Result['inspection']>();
  const [note, setNote] = useState('');
  const [busy, setBusy] = useState(false);
  const [pendingSave, setPendingSave] = useState<{ submitted?: string }>();
  const [connection, setConnection] = useState<TavernConnection>();
  const [useTranslated, setUseTranslated] = useState(false);
  const [settings, setSettings] = useState<Settings>({...defaults, ...conversation.settings});
  const composer = useRef<ComposerHandle>(null);
  const [history, setHistory] = useState<Conversation[]>([]);
  const [characters,setCharacters]=useState<Array<{assetId:string;name:string}>>([]);
  const [sessionQuery,setSessionQuery]=useState('');
  const branches=new Map<string,Conversation[]>();
  for(const item of history){
    const parent=item.settings?.parentId;
    if(parent){const list=branches.get(parent)??[];list.push(item);branches.set(parent,list);}
  }
  const ordered:{item:Conversation;depth:number}[]=[],seen=new Set<string>();
  const ids=new Set(history.map(item=>item.conversationId));
  for(const root of [...history.filter(item=>!ids.has(item.settings?.parentId??'')),...history]){
    const pending=[{item:root,depth:0}];
    while(pending.length){
      const row=pending.pop()!,id=row.item.conversationId;
      if(!id||seen.has(id))continue;
      seen.add(id);
      if(id===conversation.conversationId || [row.item.settings?.title,row.item.settings?.notes,row.item.settings?.tags].join(' ').toLowerCase().includes(sessionQuery.trim().toLowerCase()))ordered.push(row);
      for(const item of (branches.get(id)??[]).slice().reverse())pending.push({item,depth:row.depth+1});
    }
  }
  const [books, setBooks] = useState<Array<{ assetId: string; name: string }>>([]);
  const [greeting, setGreeting] = useState(0);

  const locale = useLanguage();
  const abort = useRef<AbortController | undefined>(undefined);
  const active = useRef(true);
  const path = '/api/v1/tavern/assets/' + encodeURIComponent(assetId);

  const refresh = async () => {
    if (privateSession) return;
    const value = await request<{ items: Conversation[] }>(path + '/conversations');
    if (active.current) setHistory(value.items);
  };

  useEffect(() => {
    active.current = true;
    const controller = new AbortController();
    void Promise.all([
      refresh(),
      request<{ items: Array<{ assetId: string; name: string; kind: string }> }>('/api/v1/tavern/assets', {
        signal: controller.signal,
      }).then((value) => {
        if (!controller.signal.aborted) {setBooks(value.items.filter(row=>row.kind==='lorebook'));setCharacters(value.items.filter(row=>row.kind==='character'&&row.assetId!==assetId));}
      }),
    ]).catch((error) => {
      if (!controller.signal.aborted) setNote(String(error.message));
    });
    return () => {
      active.current = false;
      controller.abort();
      abort.current?.abort();
    };
  }, [path]);

  const save = async (messages = rows, submitted?: string) => {
    const owner = composer.current;
    if (!active.current) return;
    if (privateSession) {
      // 临时会话只清空已发送的输入，沿用输入框本身的无痕隔离。
      owner?.afterSave(undefined, submitted);
      return;
    }
    const value = await request<Conversation>(path + '/conversations', {
      method: 'POST',
      body: JSON.stringify({ ...conversation, messages, settings }),
    });
    if (active.current) {
      setPendingSave(undefined);
      owner?.afterSave(value.conversationId, submitted);
      setConversation(value);
      // The write has committed. A failed history refresh must not replay the POST.
      await refresh().catch(() => { if (active.current) showToast(t('加载失败'), 'warning'); });
      return value;
    }
  };

  const saveCurrent = async () => {
    if (busy || privateSession) return;
    setBusy(true);
    try {
      if (await save(rows, pendingSave?.submitted)) setNote(t('会话已保存。'));
    } catch (error) {
      if (active.current) {
        setPendingSave(pendingSave ?? {});
        setNote(t('保存失败：') + String((error as Error).message));
      }
    } finally {
      if (active.current) setBusy(false);
    }
  };

  const saveAndExport = async () => {
    if (privateSession || busy) return;
    setBusy(true);
    setNote('');
    try {
      const saved = await save(rows, pendingSave?.submitted).catch((error) => {
        if (active.current) setPendingSave(pendingSave ?? {});
        throw error;
      });
      if (!active.current || !saved?.conversationId) return;
      const data = await request(path + '/conversations/' + encodeURIComponent(saved.conversationId) + '/export', {
        method: 'POST',
        body: JSON.stringify({ version: saved.version }),
      });
      if (!active.current) return;
      const url = URL.createObjectURL(new Blob([JSON.stringify(data)], { type: 'application/json' }));
      try {
        const link = document.createElement('a');
        link.href = url;
        link.download = 'conversation.json';
        link.click();
      } finally {
        setTimeout(() => URL.revokeObjectURL(url), 1000);
      }
    } catch (error) {
      if (active.current) setNote(error instanceof Error ? error.message : t('导出失败，请重试'));
    } finally {
      if (active.current) setBusy(false);
    }
  };

  const start = async (draft: string, continuation = false, regenerate = false) => {
    if (busy || pendingSave || (!continuation && !regenerate && !draft.trim())) return;
    if (regenerate && (rows.at(-1)?.alternatives?.length??0)>=maxReplyVariants) return;
    const lastName=rows.at(-1)?.name;
    const replyId=(continuation||regenerate)&&lastName?characters.find(row=>row.name===lastName)?.assetId??'':settings.speakerId;
    const replyName=characters.find(row=>row.assetId===replyId)?.name??name;
    const original = rows;
    const sent = draft;
    const next = regenerate ? rows.slice(0, -1) : continuation ? rows : [...rows, { role: 'user', content: draft }];
    const controller = new AbortController();
    abort.current = controller;
    setRows(next);
    setBusy(true);
    setNote('');
    let partial = '';
    let generated = false;
    const updated = (text: string) =>
      continuation && next.at(-1)?.role === 'assistant'
        ? [...next.slice(0, -1), { ...next.at(-1)!, content: next.at(-1)!.content + text, status: 'complete' }]
        : [...next, { role: 'assistant', name:replyName, content: text, status: 'complete' }];
    try {
      const result = await generate(
        path + '/reply',
        {
          connectionId: connection?.connectionId,
          messages: next,
          ...settings,
          speakerId:replyId,
          continuation,
          stream: true,
          locale,
          useTranslatedLore: useTranslated,
        },
        controller.signal,
        (text) => {
          partial += text;
          if (active.current) setRows(updated(partial));
        },
      );
      generated = true;
      const prior = regenerate ? rows.at(-1) : undefined;
      const complete = updated(result.content);
      if (complete.at(-1)?.role === 'assistant' && result.finishReason === 'length') {
        complete[complete.length - 1] = { ...complete.at(-1)!, status: 'length' };
      }
      if (regenerate && prior && complete.at(-1)?.role === 'assistant') {
        complete[complete.length - 1] = {
          ...complete.at(-1)!,
          alternatives: [...(prior.alternatives ?? []), { role: 'assistant', content: prior.content, name:prior.name, status:prior.status }],
        };
      }
      if (active.current) {
        setInspection(result.inspection);
        setRows(complete);
        setNote(
          (result.matchedEntries ? t('匹配世界书条目：') + result.matchedEntries : '') +
            (result.trimmedHistory ? t('；已按上下文预算裁剪较早历史。') : '') +
            (result.unsupportedEntries ? t('；部分扩展世界书规则未执行：') + result.unsupportedEntries : '') +
            (result.finishReason === 'length' ? t('；达到输出上限，可选择续写。') : ''),
        );
        await save(complete, !continuation && !regenerate ? sent : undefined);
      }
    } catch (error) {
      if (active.current) {
        if (generated) {
          setPendingSave({submitted: !continuation && !regenerate ? sent : undefined});
          setNote(t('保存失败：') + String((error as Error).message));
        } else {
          if (!partial) {
            setRows(original);
          } else if (regenerate) {
            // Keep the selected answer and all its variants. The failed draft is optional.
            const prior = original.at(-1)!;
            const draftReply: ReplyVariant = { role: 'assistant', name: replyName, content: partial, status: 'incomplete' };
            setRows([...original.slice(0, -1), { ...prior, alternatives: [...(prior.alternatives ?? []), draftReply] }]);
          } else {
            const interrupted = updated(partial);
            interrupted[interrupted.length - 1] = { ...interrupted.at(-1)!, status: 'incomplete' };
            setRows(interrupted);
          }
          setNote(
            controller.signal.aborted
              ? t('生成已取消，输入与已接收内容已保留。')
              : t('发送失败，输入和会话已保留：') + String((error as Error).message),
          );
        }
      }
    } finally {
      if (active.current) setBusy(false);
    }
  };

  const replace = (text: string) => text.replaceAll('{{char}}', name).replaceAll('{{user}}', settings.userName);
  const options = [initialGreeting, ...greetings].filter(Boolean);
  const change = <K extends keyof Settings>(key: K, value: Settings[K]) => setSettings((prior) => ({ ...prior, [key]: value }));

  const [editing, setEditing] = useState<number>();
  const [editText, setEditText] = useState('');
  const [conflict, setConflict] = useState(false);
  const [latest, setLatest] = useState<Conversation>();
  const newDefaults = useRef(defaults);
  const checkLatest = async () => {
    if (busy || !conversation.conversationId || privateSession) return;
    setBusy(true);
    try {
      const result = await request<{items: Conversation[]}>(path + '/conversations');
      if (!active.current) return;
      setHistory(result.items);
      setLatest(result.items.find(item => item.conversationId === conversation.conversationId) ?? {});
    } catch (error) {
      setNote(String((error as Error).message));
    } finally {
      if (active.current) setBusy(false);
    }
  };

  const hasUnsaved = () => !!pendingSave || composer.current?.flush() === false ||
    (editing !== undefined && editText !== rows[editing]?.content) ||
    stableStringify(rows) !==
      stableStringify(conversation.messages ?? (initialGreeting ? [{ role: 'assistant', content: initialGreeting }] : [])) ||
    stableStringify(comparableSettings(settings)) !==
      stableStringify(comparableSettings(conversation.conversationId ? conversation.settings : newDefaults.current));

  const confirmSwitch = async () => !hasUnsaved() || (await confirmAction(t('切换会话将丢弃未保存的内容，继续？')));

  const updateMessages = async (next: Message[]): Promise<boolean> => {
    if (privateSession) {
      setRows(next);
      return true;
    }
    setBusy(true);
    try {
      if (!(await save(next))) return false;
      setRows(next);
      setConflict(false);
      setLatest(undefined);
      setNote(t('会话已保存。'));
      return true;
    } catch (error) {
      if (error instanceof ApiError && error.status === 409 && editing !== undefined) setConflict(true);
      setNote(t('保存失败：') + String((error as Error).message));
      return false;
    } finally {
      setBusy(false);
    }
  };

  const switchAlternative = async (index: number) => {
    const message = rows[index];
    const alts = message?.alternatives ?? [];
    if (busy || !message || !alts.length) return;
    const next = [...rows];
    const current:ReplyVariant = {role:'assistant',content:message.content,name:message.name,status:message.status};
    next[index] = { ...alts[0]!, name:alts[0]!.name??message.name, alternatives: [...alts.slice(1), current] };
    await updateMessages(next);
  };

  const branch = async (index: number) => {
    if (privateSession || pendingSave || !(await confirmSwitch()) || !active.current) return;
    setBusy(true);
    try {
      const next = rows.slice(0, index + 1);
      followTail.current = true;
      const value = await request<Conversation>(path + '/conversations', {
        method: 'POST',
        body: JSON.stringify({ messages: next, settings:{...settings,parentId:conversation.conversationId} }),
      });
      setConversation(value);
      setSuggestedMemory('');
      setInspection(undefined);
      setEditing(undefined);
      setEditText('');
      setSettings({...defaults,...value.settings});
      setRows(next);
      await refresh();
      setNote(t('会话已保存。'));
    } catch (error) {
      setNote(t('保存失败：') + String((error as Error).message));
    } finally {
      setBusy(false);
    }
  };

  const resetToNewConversation = () => {
    followTail.current = true;
    setEditing(undefined);
    setEditText('');
    setSuggestedMemory('');
    setInspection(undefined);
    setPendingSave(undefined);
    setConversation({});
    newDefaults.current = connection ? {
      ...defaults, temperature: connection.temperature, maxTokens: connection.maxTokens, contextTokens: connection.contextTokens,
    } : defaults;
    setSettings(newDefaults.current);
    setRows(options[greeting] ? [{ role: 'assistant', content: options[greeting]! }] : []);
    setNote('');
  };

  const removeCurrentConversation = async () => {
    if (!conversation.conversationId) return;
    const ok = await confirmAction({
      title: t('删除当前已保存的会话？'),
      confirmLabel: t('删除'),
      danger: true,
    });
    if (!ok) return;
    setBusy(true);
    try {
      await api.tavernDeleteConversation(assetId, conversation.conversationId);
      composer.current?.discard();
      resetToNewConversation();
      await refresh();
      showToast(t('会话已删除'), 'success');
    } catch (err) {
      setNote(String((err as Error).message));
    } finally {
      setBusy(false);
    }
  };

  useEffect(() => {
    const handler = (event: BeforeUnloadEvent) => {
      if (hasUnsaved() || busy) event.preventDefault();
    };
    window.addEventListener('beforeunload', handler);
    return () => window.removeEventListener('beforeunload', handler);
  });

  // Keep the conversation mounted on SPA navigation, including repeated browser backs.
  const warnPending = () => showToast(t('进度尚未保存'), 'warning');
  useBackDismissable(!!pendingSave, warnPending, true);
  useEffect(() => {
    if (!pendingSave) return;
    const block = (event: Event) => {
      event.preventDefault();
      warnPending();
    };
    window.addEventListener('hp:before-navigate', block);
    return () => window.removeEventListener('hp:before-navigate', block);
  }, [pendingSave]);

  const container = useRef<HTMLElement>(null);
  useLayoutEffect(() => {
    const element = container.current;
    const visual = window.visualViewport;
    if (!element) return;
    const compact = matchMedia('(max-width: 839px)');
    const update = () => {
      if (!compact.matches || !visual) {
        element.style.removeProperty('--chat-height');
        return;
      }
      element.style.setProperty('--chat-height', visual.height + 'px');
      const input = element.querySelector<HTMLElement>('.tavern-composer textarea:focus');
      if (input) {
        const bottom = input.getBoundingClientRect().bottom - (visual.offsetTop + visual.height);
        if (bottom > -8) window.scrollBy({top: bottom + 8, behavior: 'instant'});
      }
    };
    update();
    if (compact.matches) element.scrollIntoView({block: 'start', behavior: 'instant'});
    compact.addEventListener('change', update);
    visual?.addEventListener('resize', update);
    return () => {
      compact.removeEventListener('change', update);
      visual?.removeEventListener('resize', update);
    };
  }, []);

  const focusConnection = useRef(false);
  const connectionPanel = useRef<HTMLDetailsElement>(null);
  const followTail = useRef(true);
  const [toolsOpen, setToolsOpen] = useState(false);
  const settingsToggle = useRef<HTMLButtonElement>(null);
  const settingsClose = useRef<HTMLButtonElement>(null);
  const settingsDialog = useRef<HTMLDialogElement>(null);
  const settingsOpener = useRef<HTMLButtonElement | null>(null);
  const closeSettings = () => {
    settingsDialog.current?.close();
    setToolsOpen(false);
    const opener = settingsOpener.current;
    (opener?.isConnected ? opener : settingsToggle.current)?.focus();
  };
  useLayoutEffect(() => {
    const dialog = settingsDialog.current;
    if (!toolsOpen || !dialog) return;
    const compact = matchMedia('(max-width: 839px)');
    const present = () => {
      const active = document.activeElement;
      const focused = active instanceof HTMLElement && dialog.contains(active) ? active : settingsClose.current;
      const top = dialog.scrollTop;
      if (dialog.open) dialog.close();
      if (compact.matches) dialog.showModal();
      else dialog.show();
      dialog.scrollTop = top;
      if (!focusConnection.current) focused?.focus({ preventScroll: true });
    };
    present();
    compact.addEventListener('change', present);
    return () => {
      compact.removeEventListener('change', present);
      dialog.close();
    };
  }, [toolsOpen]);
  useLayoutEffect(() => {
    const details = connectionPanel.current;
    if (!toolsOpen || !details || !focusConnection.current) return;
    focusConnection.current = false;
    details.open = true;
    const tools = details.closest<HTMLElement>('.tavern-tools');
    details.querySelector('summary')?.focus({preventScroll: true});
    if (tools) tools.scrollTop += details.getBoundingClientRect().top - tools.getBoundingClientRect().top - (settingsClose.current?.parentElement?.offsetHeight ?? 12);
  }, [toolsOpen]);

  return (
    <section ref={container} className="section-block tavern-conversation">
      <header className="tavern-chat-header">
        <div>
          <h2>{name || t('会话')}</h2>
          <span role="status">{pendingSave ? t('进度尚未保存') : busy ? t('正在生成') : connection?.usable ? t('可以开始对话') : t('尚未配置服务')}</span>
        </div>
        {pendingSave && <button className="chip" disabled={busy} onClick={() => void saveCurrent()}>{t('重试保存')}</button>}
        <button ref={settingsToggle} className="chip" aria-expanded={toolsOpen} aria-haspopup="dialog" onClick={event => {
          if (toolsOpen) closeSettings();
          else {
            settingsOpener.current = event.currentTarget;
            setToolsOpen(true);
          }
        }}>
          {t(toolsOpen ? '关闭会话设置' : '会话设置')}
        </button>
        <div className="tavern-disclosure">
          <p>{t('生成时，消息、对话历史、角色、人设、记忆和匹配的世界书内容可能发送给 {host}。', {
            host: connection ? new URL(connection.endpoint).host : t('你配置的 AI 服务'),
          })}</p>
          {privateSession && <p>{t('无痕模式下此会话不会保存。')}</p>}
        </div>
      </header>

      <TavernMessages key={conversation.conversationId} rows={rows} followTail={followTail} editing={editing !== undefined}>
        {(message, index) => (
          <li key={index} data-role={message.role} data-message-index={index}
            aria-setsize={rows.length} aria-posinset={index + 1}>
            <div className="tavern-identity">
              {message.role === 'assistant' && avatar ? (
                <img src={avatar} alt="" />
              ) : (
                <span aria-hidden="true">{(message.name || (message.role === 'user' ? settings.userName : name || t('角色'))).slice(0, 1)}</span>
              )}
              <strong>{message.name || (message.role === 'user' ? settings.userName : name || t('角色'))}</strong>
              {message.alternatives?.length ? (
                <small className="chapter-state">({message.alternatives.length + 1})</small>
              ) : null}
            </div>
            {editing === index ? (
              <form
                onSubmit={(event) => {
                  event.preventDefault();
                  if (!busy && editText.trim()) {
                    void (async () => {
                      const ok = await updateMessages(rows.map((row, i) => (i === index ? { ...row, content: editText } : row)));
                      if (ok && active.current) {
                        setEditing(undefined);
                        setEditText('');
                      }
                    })();
                  }
                }}
              >
                <textarea
                  style={textAreaStyle}
                  value={editText}
                  readOnly={busy}
                  onChange={(event) => setEditText(event.target.value)}
                  aria-label={t('编辑消息')}
                  maxLength={100000}
                />
                <div className="action-row">
                  <button type="submit" disabled={busy || !editText.trim()}>
                    {t('保存')}
                  </button>
                  <button type="button" disabled={busy} onClick={() => { setEditing(undefined); setEditText(''); }}>
                    {t('取消')}
                  </button>
                  <button type="button" onClick={async () => {
                    try {
                      await navigator.clipboard.writeText(editText);
                      showToast(t('已复制文字'), 'success');
                    } catch { showToast(t('复制失败，请重试'), 'danger'); }
                  }}>{t('复制')}</button>
                  {conflict && <button type="button" disabled={busy} onClick={() => void checkLatest()}>{t('查看新版')}</button>}
                </div>
                {conflict && latest && <div role="status">
                  <strong>{t('服务端版本')}</strong>
                  <p style={{whiteSpace: 'pre-wrap', overflowWrap: 'anywhere'}}>{latest.messages?.[index]?.content ?? t('暂无内容')}</p>
                </div>}
              </form>
            ) : (
              <>
                <MessageText text={replace(message.content)} />
                {message.status === 'incomplete' && <small className="chapter-state">{t('操作未完成，请重试。')}</small>}
                {message.status === 'length' ? (
                  <small className="chapter-state">{t('回复达到输出上限，可继续生成。')}</small>
                ) : null}
              </>
            )}
            <div className="tavern-message-actions" role="group" aria-label={t('消息操作')}>
                <button
                  type="button"
                  disabled={busy || !!pendingSave || editing !== undefined}
                  onClick={() => {
                    setConflict(false);
                    setLatest(undefined);
                    setEditing(index);
                    setEditText(message.content);
                  }}
                >
                  {t('编辑消息')}
                </button>
                {!privateSession && <button type="button" disabled={busy || !!pendingSave || editing !== undefined} onClick={() => void branch(index)}>
                  {t('从此处分支')}
                </button>}
                {message.alternatives?.length ? (
                  <button type="button" disabled={busy || !!pendingSave || editing !== undefined} onClick={() => void switchAlternative(index)}>
                    {t('切换候选回复')}
                  </button>
                ) : null}
                {index + 1 < rows.length && (
                  <button type="button" className="danger-action" disabled={busy || !!pendingSave || editing !== undefined} onClick={async () => {
                    if (await confirmAction({
                      title: t('回滚到此处？'),
                      description: t('保留此条消息，删除后续消息。若要保留原对话，请选择从此处分支。'),
                      confirmLabel: t('回滚'),
                      danger: true,
                    })) await updateMessages(rows.slice(0, index + 1));
                  }}>
                    {t('回滚到此处')}
                  </button>
                )}
                <button
                  type="button"
                  className="danger-action"
                  disabled={busy || !!pendingSave || editing !== undefined}
                  onClick={async () => {
                    if (await confirmAction({ title: t('将删除此条及后续消息，继续？'), confirmLabel: t('删除 {count} 条消息', { count: rows.length - index }), danger: true })) {
                      void updateMessages(rows.slice(0, index));
                    }
                  }}
                >
                  {t('删除')}
                </button>
            </div>
          </li>
        )}
      </TavernMessages>

      <TavernComposer ref={composer} asset={assetId} conversation={conversation.conversationId}
        connected={!!connection?.usable && !pendingSave} busy={busy || editing !== undefined} note={note} assistant={rows.at(-1)?.role === 'assistant'}
        hasHistory={rows.length > 1} variantsFull={(rows.at(-1)?.alternatives?.length ?? 0) >= maxReplyVariants}
        onStart={(text, continuation, regenerate) => {
          followTail.current = true;
          void start(text, continuation, regenerate);
        }}
        onCancel={() => abort.current?.abort()} />

      {!connection?.usable ? (
        <div className="action-row tavern-connection-hint">
          <p>{t('开始对话需要自行配置 AI 服务。')}</p>
          <button
            className="chip"
            aria-haspopup="dialog"
            onClick={event => {
              settingsOpener.current = event.currentTarget;
              focusConnection.current = true;
              setToolsOpen(true);
            }}
          >
            {t('AI连接设置')}
          </button>
        </div>
      ) : null}

      <dialog ref={settingsDialog} className="tavern-tools" hidden={!toolsOpen} aria-label={t('会话设置')}
        onCancel={event => { event.preventDefault(); closeSettings(); }}
        onKeyDown={event => {
          if (event.key === 'Escape' && !event.defaultPrevented && !event.nativeEvent.isComposing) {
            event.preventDefault();
            closeSettings();
          }
        }}>
        <div className="tavern-tools-heading">
          <strong>{t('会话设置')}</strong>
          <button ref={settingsClose} type="button" className="chip" onClick={closeSettings}>{t('关闭会话设置')}</button>
        </div>
        {!privateSession && <div className="action-row">
          <button
            className="chip"
            disabled={busy}
            onClick={() => void saveCurrent()}
          >
            {t('保存会话')}
          </button>
          <button type="button" className="chip" disabled={busy} onClick={() => void saveAndExport()}>
            {t('保存并导出会话')}
          </button>
          {conversation.conversationId ? (
            <button type="button" className="chip danger-action" disabled={busy} onClick={() => void removeCurrentConversation()}>
              {t('删除会话')}
            </button>
          ) : null}
        </div>}

        <details ref={connectionPanel} className="detail-secondary">
          <summary>{t('AI连接设置')}</summary>
          <TavernConnectionEditor
            settings={settings}
            disabled={busy}
            onSelect={(value, initial) => {
              setConnection(value);
              if (initial && conversation.conversationId) return;
              if (value) {
                if (initial) newDefaults.current = {
                  ...defaults, temperature: value.temperature, maxTokens: value.maxTokens, contextTokens: value.contextTokens,
                };
                setSettings((prior) => ({
                  ...prior,
                  temperature: value.temperature,
                  maxTokens: value.maxTokens,
                  contextTokens: value.contextTokens,
                }));
              }
            }}
          />
          <label className="form-row" style={field}>
            {t('上下文长度（Token） ')}
            <input
              type="number"
              min="1024"
              max="2000000"
              disabled={busy}
              value={settings.contextTokens}
              onChange={(e) => change('contextTokens', Number(e.target.value))}
            />
          </label>
          <label className="form-row" style={field}>
            {t('单次回复上限（Token） ')}
            <input
              type="number"
              min="1"
              max="32768"
              disabled={busy}
              value={settings.maxTokens}
              onChange={(e) => change('maxTokens', Number(e.target.value))}
            />
          </label>
          <label className="form-row" style={field}>
            {t('随机程度（Temperature） ')}
            <input
              type="number"
              min="0"
              max="2"
              step=".1"
              disabled={busy}
              value={settings.temperature}
              onChange={(e) => change('temperature', Number(e.target.value))}
            />
          </label>
        </details>

        <details className="detail-secondary">
          <summary>{t('角色与世界书上下文')}</summary>
          <label className="form-row">{t('名称')}<input value={settings.title??''} onChange={e=>change('title',e.target.value)}/></label>
          <label className="form-row">{t('选择发言角色')}<select disabled={busy} value={settings.speakerId??''} onChange={e=>{const id=e.target.value;setSettings(old=>({...old,speakerId:id,castIds:[...new Set([...(old.castIds??[]),id].filter(Boolean))]}));}}><option value="">{name}</option>{characters.map(row=><option value={row.assetId} key={row.assetId}>{row.name}</option>)}</select></label>
          <label className="form-row">{t('标签')}<input maxLength={1024} value={settings.tags??''} onChange={e=>change('tags',e.target.value)}/></label>
          <label className="form-row">{t('会话笔记')}<textarea maxLength={16000} value={settings.notes??''} onChange={e=>change('notes',e.target.value)}/></label>
          <label className="form-row">{t('会话记忆')}<textarea value={settings.memory??''} onChange={e=>change('memory',e.target.value)}/></label>
          <button className="chip" disabled={busy||!!pendingSave||!connection?.usable||!rows.length} onClick={async()=>{
            setBusy(true);
            const controller=new AbortController();abort.current=controller;
            try {const result=await request<{text:string}>('/api/v1/tavern/revise',{method:'POST',signal:controller.signal,body:JSON.stringify({connectionId:connection?.connectionId,summary:true,text:[settings.memory,...rows.map(m=>(m.name??m.role)+': '+m.content)].filter(Boolean).join('\n')})});setSuggestedMemory(result.text);}
            catch(e){if(!controller.signal.aborted)setNote(String((e as Error).message));}finally{setBusy(false);}
          }}>{t('生成会话摘要')}</button>
          {suggestedMemory && <div><textarea aria-label={t('生成预览')} value={suggestedMemory} onChange={e=>setSuggestedMemory(e.target.value)}/><button className="chip" onClick={()=>{change('memory',suggestedMemory);setSuggestedMemory('');}}>{t('应用')}</button></div>}
          {inspection && <details><summary>{t('本轮提示词')}</summary>{inspection.map((m,i)=><section key={i}><strong>{m.role}</strong><p style={{whiteSpace:'pre-wrap'}}>{m.content}</p></section>)}</details>}
          <label className="form-row" style={field}>
            {t('你的名称 ')}
            <input
              disabled={busy}
              value={settings.userName}
              maxLength={256}
              onChange={(e) => change('userName', e.target.value)}
            />
          </label>
          <label className="form-row" style={field}>
            {t('你的角色设定 ')}
            <textarea
              style={textAreaStyle}
              disabled={busy}
              value={settings.persona}
              maxLength={16000}
              onChange={(e) => change('persona', e.target.value)}
            />
          </label>
          {books.map((book) => (
            <label key={book.assetId} style={{ display: 'flex', alignItems: 'center', gap: 8, minHeight: 44 }}>
              <input
                type="checkbox"
                disabled={busy}
                checked={settings.worldbookIds.includes(book.assetId)}
                onChange={(e) =>
                  change(
                    'worldbookIds',
                    e.target.checked
                      ? [...settings.worldbookIds, book.assetId]
                      : settings.worldbookIds.filter((id) => id !== book.assetId),
                  )
                }
              />
              {book.name}
            </label>
          ))}
        </details>

        <div className="action-row">
          <button
            className="chip"
            disabled={busy}
            onClick={async () => {
              if (!(await confirmSwitch())) return;
              resetToNewConversation();
            }}
          >
            {t('新会话')}
          </button>
          {options.length > 1 ? (
            <label className="form-row" style={field}>
              {t('开场白 ')}
              <select
                disabled={busy || !!pendingSave || !!conversation.conversationId}
                value={greeting}
                onChange={(e) => {
                  const index = Number(e.target.value);
                  setGreeting(index);
                  setRows([{ role: 'assistant', content: options[index]! }]);
                }}
              >
                {options.map((_, index) => (
                  <option key={index} value={index}>
                    {t('开场白 ')}
                    {index + 1}
                  </option>
                ))}
              </select>
            </label>
          ) : null}
        </div>

        {history.length>1 && <label className="form-row">{t('搜索')}<input type="search" value={sessionQuery} onChange={e=>setSessionQuery(e.target.value)}/></label>}
        {history.length ? (
          <label className="form-row" style={field}>
            {t('已保存会话 ')}
            <select
              disabled={busy}
              value={conversation.conversationId ?? ''}
              onChange={async (e) => {
                const item = history.find((row) => row.conversationId === e.target.value);
                if (item && (await confirmSwitch())) {
                  setSuggestedMemory('');
                  setInspection(undefined);
                  setEditing(undefined);
                  setEditText('');
                  followTail.current = true;
                  setPendingSave(undefined);
                  setConversation(item);
                  setRows(item.messages ?? []);
                  setSettings({ ...defaults, ...item.settings });
                }
              }}
            >
              <option value="">{t('选择会话')}</option>
              {ordered.map(({item,depth}, index) => (
                <option key={item.conversationId} value={item.conversationId}>
                  {depth?'　'.repeat(Math.min(depth-1,4))+'↳ ':''}{item.settings?.title || (t('会话 ')+(index+1))}
                </option>
              ))}
            </select>
          </label>
        ) : null}

        <TavernLoreTranslations
          assetId={assetId}
          bookIds={settings.worldbookIds}
          useTranslated={useTranslated}
          onUseTranslated={setUseTranslated}
        />
      </dialog>
    </section>
  );
}
