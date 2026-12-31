import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useId,
  useLayoutEffect,
  type MouseEvent,
  type RefObject,
  useRef,
  useState,
  type ButtonHTMLAttributes,
  type ReactNode,
} from 'react';

export const designTokens = {
  colors: {
    canvasStart: '#EAF1FC',
    canvasEnd: '#F4F1F4',
    sidebar: '#E7F0FC',
    primary: '#1268D5',
    primaryHover: '#0D58B7',
    text: '#17191D',
    secondary: '#5F6672',
    muted: '#737B88',
    success: '#277E52',
    warning: '#9A6400',
    danger: '#B44250',
    info: '#4B68B5',
  },
  radius: { nav: '20px', panel: '18px', card: '14px', control: '999px', input: '12px' },
  spacing: [4, 8, 12, 16, 24, 32, 48] as const,
} as const;

function parseHexColor(hex: string): [number, number, number] | null {
  const clean = hex.trim().replace(/^#/, '');
  if (/^[0-9a-fA-F]{3}$/.test(clean)) {
    return [
      parseInt(clean[0]! + clean[0]!, 16),
      parseInt(clean[1]! + clean[1]!, 16),
      parseInt(clean[2]! + clean[2]!, 16),
    ];
  }
  if (/^[0-9a-fA-F]{6}$/.test(clean)) {
    return [
      parseInt(clean.slice(0, 2), 16),
      parseInt(clean.slice(2, 4), 16),
      parseInt(clean.slice(4, 6), 16),
    ];
  }
  return null;
}

function rgbToHsl(r: number, g: number, b: number): [number, number, number] {
  const rn = r / 255;
  const gn = g / 255;
  const bn = b / 255;
  const max = Math.max(rn, gn, bn);
  const min = Math.min(rn, gn, bn);
  const l = (max + min) / 2;
  if (max === min) return [0, 0, l];
  const d = max - min;
  const s = l > 0.5 ? d / (2 - max - min) : d / (max + min);
  let h = 0;
  if (max === rn) h = (gn - bn) / d + (gn < bn ? 6 : 0);
  else if (max === gn) h = (bn - rn) / d + 2;
  else h = (rn - gn) / d + 4;
  return [h * 60, s, l];
}

function hslToHex(h: number, s: number, l: number): string {
  const hue = ((h % 360) + 360) % 360;
  const sat = Math.max(0, Math.min(1, s));
  const lig = Math.max(0, Math.min(1, l));
  const c = (1 - Math.abs(2 * lig - 1)) * sat;
  const x = c * (1 - Math.abs(((hue / 60) % 2) - 1));
  const m = lig - c / 2;
  let r = 0;
  let g = 0;
  let b = 0;
  if (hue < 60) [r, g, b] = [c, x, 0];
  else if (hue < 120) [r, g, b] = [x, c, 0];
  else if (hue < 180) [r, g, b] = [0, c, x];
  else if (hue < 240) [r, g, b] = [0, x, c];
  else if (hue < 300) [r, g, b] = [x, 0, c];
  else [r, g, b] = [c, 0, x];
  const toByte = (v: number) => Math.round((v + m) * 255).toString(16).padStart(2, '0');
  return `#${toByte(r)}${toByte(g)}${toByte(b)}`;
}

export function seedColorToHex(seedColor: number | string | undefined): string | undefined {
  if (typeof seedColor === 'number' && Number.isFinite(seedColor)) {
    if (seedColor === 0) return undefined;
    return `#${(seedColor >>> 0).toString(16).padStart(8, '0').slice(-6).toLowerCase()}`;
  }
  if (typeof seedColor === 'string' && parseHexColor(seedColor)) {
    const rgb = parseHexColor(seedColor)!;
    return `#${rgb.map((b) => b.toString(16).padStart(2, '0')).join('')}`;
  }
  return undefined;
}

export function hexToSeedColor(hex: string): number {
  const rgb = parseHexColor(hex);
  if (!rgb) return 0xffc96442;
  return ((0xff000000 | (rgb[0] << 16) | (rgb[1] << 8) | rgb[2]) >>> 0);
}

function accentLuminance(hex: string) {
  const [r, g, b] = parseHexColor(hex)!.map(byte => {
    const v = byte / 255;
    return v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

/** Derives WCAG AA contrast-safe accent tokens from a user seed color (ARGB int or hex string). */
export function computeSeedPalette(seedColor: number | string | undefined, mode: 'light' | 'dark') {
  const normalizedHex = seedColorToHex(seedColor);
  const rgb = normalizedHex ? parseHexColor(normalizedHex) : null;
  if (!rgb) {
    return mode === 'dark'
      ? { accent: '#d97757', accentHover: '#e59277', soft: '#33221c', onAction: '#1a1714', themeMeta: '#11100f' }
      : { accent: '#9b482c', accentHover: '#833a24', soft: '#f4e4dd', onAction: '#ffffff', themeMeta: '#f5f3ef' };
  }
  const [h, s] = rgbToHsl(rgb[0], rgb[1], rgb[2]);
  const sat = Math.max(0.38, Math.min(0.82, s));
  if (mode === 'dark') {
    const soft = hslToHex(h, sat * 0.55, 0.22);
    let lightness = 0.72;
    while (lightness < 1 && (accentLuminance(hslToHex(h, sat * 0.85, lightness)) + 0.05) / (accentLuminance(soft) + 0.05) < 4.5) {
      lightness += 0.01;
    }
    return {
      accent: hslToHex(h, sat * 0.85, lightness),
      accentHover: hslToHex(h, sat * 0.85, lightness + 0.08),
      soft,
      onAction: '#0b121c',
      themeMeta: '#0d1119',
    };
  }
  const soft = hslToHex(h, sat * 0.65, 0.93);
  let lightness = 0.39;
  while (lightness > 0 && (accentLuminance(soft) + 0.05) / (accentLuminance(hslToHex(h, sat, lightness)) + 0.05) < 4.5) {
    lightness -= 0.01;
  }
  return {
    accent: hslToHex(h, sat, lightness),
    accentHover: hslToHex(h, sat, lightness - 0.07),
    soft,
    onAction: '#ffffff',
    themeMeta: '#edf1f8',
  };
}

export function applySeedTheme(
  seedColor: number | string | undefined,
  mode: 'light' | 'dark',
  customMetaColor?: string,
) {
  if (typeof document === 'undefined') return;
  const palette = computeSeedPalette(seedColor, mode);
  const root = document.documentElement;
  root.style.setProperty('--control-accent', palette.accent);
  root.style.setProperty('--control-accent-hover', palette.accentHover);
  root.style.setProperty('--control-soft', palette.soft);
  root.style.setProperty('--user-on-accent', palette.onAction);
  const meta = document.querySelector<HTMLMetaElement>('meta[name="theme-color"]');
  if (meta) meta.content = customMetaColor ?? palette.themeMeta;
}

export function StatusMessage({
  tone = 'info',
  title,
  children,
}: {
  tone?: 'info' | 'success' | 'warning' | 'danger';
  title: string;
  children?: ReactNode;
}) {
  return (
    <section className={`status status-${tone}`} role={tone === 'danger' ? 'alert' : 'status'} aria-live="polite">
      <strong>{title}</strong>
      {children ? <div className="status-body">{children}</div> : null}
    </section>
  );
}

export function Button({
  variant = 'tonal',
  className = '',
  ...props
}: ButtonHTMLAttributes<HTMLButtonElement> & {
  variant?: 'tonal' | 'primary' | 'ghost' | 'danger';
}) {
  const variantClass =
    variant === 'primary'
      ? 'primary-link'
      : variant === 'danger'
        ? 'button danger-action'
        : variant === 'ghost'
          ? 'button ghost-button'
          : 'button';
  return <button {...props} className={`${variantClass} ${className}`.trim()} />;
}

export function Chip({
  active = false,
  className = '',
  ...props
}: ButtonHTMLAttributes<HTMLButtonElement> & { active?: boolean }) {
  return (
    <button
      type="button"
      aria-pressed={active || props['aria-pressed']}
      {...props}
      className={`chip ${active ? 'active' : ''} ${className}`.trim()}
    />
  );
}

export function SegmentedTabs<T extends string>({
  items,
  value,
  onChange,
  ariaLabel,
}: {
  items: ReadonlyArray<{ value: T; label: string; badge?: number | string }>;
  value: T;
  onChange: (next: T) => void;
  ariaLabel?: string;
}) {
  return (
    <div className="segmented-tabs" role="tablist" aria-label={ariaLabel}>
      {items.map((item, index) => (
        <button
          key={item.value}
          type="button"
          role="tab"
          tabIndex={value === item.value ? 0 : -1}
          onKeyDown={event => {
            const list = event.currentTarget.parentElement;
            if (!list || event.altKey || event.ctrlKey || event.metaKey) return;
            const forward = getComputedStyle(list).direction === 'rtl' ? -1 : 1;
            let next = index;
            switch (event.key) {
              case 'ArrowRight': next += forward; break;
              case 'ArrowLeft': next -= forward; break;
              case 'Home': next = 0; break;
              case 'End': next = items.length - 1; break;
              default: return;
            }
            event.preventDefault();
            const target = (next + items.length) % items.length;
            list.querySelectorAll<HTMLButtonElement>('[role=tab]')[target]?.focus();
            onChange(items[target]!.value);
          }}
          aria-selected={value === item.value}
          className={`segmented-tab ${value === item.value ? 'active' : ''}`}
          onClick={() => onChange(item.value)}
        >
          <span>{item.label}</span>
          {item.badge !== undefined ? <small className="segmented-badge">{item.badge}</small> : null}
        </button>
      ))}
    </div>
  );
}

export function Skeleton({
  className = '',
  aspectRatio,
  height,
}: {
  className?: string;
  aspectRatio?: string;
  height?: number | string;
}) {
  return (
    <div
      aria-hidden="true"
      className={`skeleton-block ${className}`.trim()}
      style={{ aspectRatio, height }}
    />
  );
}

export function CoverCardSkeleton({ aspectRatio = '7 / 10' }: { aspectRatio?: string | number }) {
  return (
    <div className="work-card browse-cover-card skeleton-card" aria-hidden="true">
      <div className="browse-cover-frame home-skeleton-cover" style={{ aspectRatio: String(aspectRatio) }} />
      <div className="browse-card-body work-meta">
        <div className="home-skeleton-line home-skeleton-line-title" />
        <div className="home-skeleton-line home-skeleton-line-meta" />
      </div>
    </div>
  );
}

export function EmptyState({ title, detail, action, icon, pageTitle = false }: { title: string; pageTitle?: boolean; detail: string; action?: ReactNode; icon?: ReactNode }) {
  return (
    <div className="empty-state">
      {icon ? <span className="empty-mark" aria-hidden="true">{icon}</span> : <svg
        aria-hidden="true"
        className="empty-mark"
        width="40"
        height="40"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        strokeWidth="1.5"
      >
        <path d="M3 7h6l2 2h10v11H3zM3 7V4h7l2 3h9v2" />
      </svg>}
      {pageTitle ? <h1 className="empty-title">{title}</h1> : <strong className="empty-title">{title}</strong>}
      <p>{detail}</p>
      {action ? <div className="empty-action">{action}</div> : null}
    </div>
  );
}

const UILabelsContext = createContext<(text: string) => string>((text) => text);

// Clicks in the padding are inside the dialog, even when the dialog itself is the target.
function isDialogBackdrop(event: MouseEvent<HTMLDialogElement>) {
  if (event.target !== event.currentTarget) return false;
  const bounds = event.currentTarget.getBoundingClientRect();
  return event.clientX < bounds.left || event.clientX >= bounds.right ||
    event.clientY < bounds.top || event.clientY >= bounds.bottom;
}

// Conditional dialogs can be removed from the DOM before the native close
// algorithm restores focus. Keep the opener for that lifetime, including Esc.
function useModalDialog(ref: RefObject<HTMLDialogElement | null>, open: boolean) {
  useLayoutEffect(() => {
    const dialog = ref.current;
    if (!open || !dialog) return;
    const opener = document.activeElement;
    if (!dialog.open) {
      try { dialog.showModal(); } catch { dialog.setAttribute('open', ''); }
    }
    return () => {
      queueMicrotask(() => {
        if (dialog.isConnected && dialog.open) return;
        if (document.activeElement !== document.body && document.activeElement !== null) return;
        if (opener instanceof HTMLElement && opener.isConnected && !opener.closest('[inert]')) {
          opener.focus({ preventScroll: true });
        }
      });
    };
  }, [ref, open]);
}

/** Small viewports use a bottom sheet. Larger ones can also open a side panel. */
export function AdaptiveSheet({
  open,
  title,
  onClose,
  closeLabel,
  side = 'bottom',
  children,
  footer,
}: {
  open: boolean;
  title: string;
  onClose: () => void;
  closeLabel?: string;
  side?: 'bottom' | 'right';
  children: ReactNode;
  footer?: ReactNode;
}) {
  const tr = useContext(UILabelsContext);
  const resolvedCloseLabel = closeLabel ?? tr('关闭');
  const dialogRef = useRef<HTMLDialogElement>(null);
  const titleId = useId();
  const drag = useRef<{ id: number; startY: number } | null>(null);
  const [dragOffset, setDragOffset] = useState(0);

  function resetDrag() {
    drag.current = null;
    setDragOffset(0);
  }

  useModalDialog(dialogRef, open);

  if (!open) return null;

  return (
    <dialog
      ref={dialogRef}
      className={`adaptive-sheet adaptive-sheet-${side}`}
      aria-labelledby={titleId}
      style={dragOffset > 0 ? { transform: `translateY(${dragOffset}px)`, transition: 'none' } : undefined}
      onCancel={(event) => {
        if (event.target !== event.currentTarget) return;
        event.preventDefault();
        resetDrag();
        onClose();
      }}
      onClose={(event) => {
        if (event.target !== event.currentTarget) return;
        resetDrag();
        onClose();
      }}
      onClick={(event) => {
        if (isDialogBackdrop(event)) onClose();
      }}
    >
      <div
        className="adaptive-sheet-handle"
        aria-hidden="true"
        onPointerDown={(event) => {
          if (!event.isPrimary || event.button !== 0) return;
          event.currentTarget.setPointerCapture(event.pointerId);
          drag.current = { id: event.pointerId, startY: event.clientY };
        }}
        onPointerMove={(event) => {
          if (drag.current?.id !== event.pointerId) return;
          setDragOffset(Math.max(0, event.clientY - drag.current.startY));
        }}
        onPointerUp={(event) => {
          if (drag.current?.id !== event.pointerId) return;
          const dismiss = event.clientY - drag.current.startY > 90;
          resetDrag();
          if (dismiss) onClose();
        }}
        onLostPointerCapture={(event) => {
          if (drag.current?.id === event.pointerId) resetDrag();
        }}
        onPointerCancel={(event) => {
          if (drag.current?.id === event.pointerId) resetDrag();
        }}
      >
        <span />
      </div>
      <header className="adaptive-sheet-header">
        <h2 id={titleId}>{title}</h2>
        <button type="button" className="chip" onClick={onClose}>
          {resolvedCloseLabel}
        </button>
      </header>
      <div className="adaptive-sheet-body">{children}</div>
      {footer ? <footer className="adaptive-sheet-footer">{footer}</footer> : null}
    </dialog>
  );
}

export interface ConfirmOptions {
  title: string;
  description?: ReactNode;
  confirmLabel?: string;
  cancelLabel?: string;
  danger?: boolean;
}

type ConfirmResolver = (confirmed: boolean) => void;

let globalConfirmHandler: ((options: ConfirmOptions) => Promise<boolean>) | null = null;

/** Imperative async replacement for window.confirm() across the entire Web client. */
export function confirmAction(options: ConfirmOptions | string): Promise<boolean> {
  const normalized: ConfirmOptions = typeof options === 'string' ? { title: options } : options;
  if (globalConfirmHandler) return globalConfirmHandler(normalized);
  return Promise.resolve(false);
}

const ConfirmContext = createContext<(options: ConfirmOptions) => Promise<boolean>>(confirmAction);
export function useConfirm() {
  return useContext(ConfirmContext);
}

export function ConfirmProvider({
  children,
  defaultConfirmLabel,
  defaultCancelLabel,
  translate = (text: string) => text,
}: {
  children: ReactNode;
  defaultConfirmLabel?: string;
  defaultCancelLabel?: string;
  translate?: (text: string) => string;
}) {
  const [pending, setPending] = useState<{ options: ConfirmOptions; resolve: ConfirmResolver } | null>(null);
  const dialogRef = useRef<HTMLDialogElement>(null);
  const description = useRef<HTMLDivElement>(null);
  const defaultAction = useRef<HTMLButtonElement>(null);
  const titleId = useId();
  const descriptionId = useId();

  const ask = useCallback((options: ConfirmOptions) => {
    return new Promise<boolean>((resolve) => {
      setPending((prev) => {
        prev?.resolve(false);
        return { options, resolve };
      });
    });
  }, []);

  useEffect(() => {
    globalConfirmHandler = ask;
    return () => {
      if (globalConfirmHandler === ask) globalConfirmHandler = null;
    };
  }, [ask]);

  useModalDialog(dialogRef, !!pending);
  useLayoutEffect(() => {
    // A scrollable description can otherwise win initial focus in showModal().
    defaultAction.current?.focus();
    const body = description.current;
    if (!body) return;
    // Only long confirmations need a separate keyboard stop to review the list.
    const update = () => { body.tabIndex = body.scrollHeight > body.clientHeight ? 0 : -1; };
    body.scrollTop = 0;
    update();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(update);
    observer.observe(body);
    return () => observer.disconnect();
  }, [pending]);

  const settle = (value: boolean) => {
    const current = pending;
    setPending(null);
    current?.resolve(value);
  };

  return (
    <UILabelsContext.Provider value={translate}>
      <ConfirmContext.Provider value={ask}>
        {children}
        {pending ? (
          <dialog
            ref={dialogRef}
            className="confirm-dialog"
            aria-labelledby={titleId}
            aria-describedby={pending.options.description ? descriptionId : undefined}
            onCancel={(e) => {
              e.preventDefault();
              settle(false);
            }}
            onClick={(e) => {
              if (isDialogBackdrop(e)) settle(false);
            }}
          >
            <h2 id={titleId}>{pending.options.title}</h2>
            {pending.options.description ? (
              <div className="confirm-dialog-desc" id={descriptionId} ref={description} tabIndex={-1}>{pending.options.description}</div>
            ) : null}
            <div className="action-row confirm-dialog-actions">
              <button type="button" className="chip" ref={pending.options.danger ? defaultAction : undefined} onClick={() => settle(false)}>
                {pending.options.cancelLabel ?? defaultCancelLabel ?? translate('取消')}
              </button>
              <button
                type="button"
                ref={pending.options.danger ? undefined : defaultAction}
                className={pending.options.danger ? 'button danger-action' : 'primary-link'}
                onClick={() => settle(true)}
              >
                {pending.options.confirmLabel ?? defaultConfirmLabel ?? translate('确认')}
              </button>
            </div>
          </dialog>
        ) : null}
      </ConfirmContext.Provider>
    </UILabelsContext.Provider>
  );
}

export interface ToastAction {
  /** A newer write to this resource supersedes the previous undo token. */
  replaceKey?: string;
  /** Independent actions run in sequence. Actions sharing a revision must supply one atomic write. */
  batch?: {
    key: string;
    perform?: (actions: ToastAction[]) => Promise<void>;
    message: (count: number) => string;
    label: (count: number) => string;
    failure: (count: number, reason: unknown, total: number) => string;
  };
  actionLabel: string;
  onAction: () => void | Promise<void>;
  /** Transfer a timed-out action to its owning page. Superseded actions never expire. */
  onExpire?: () => void;
}

export interface ToastItem {
  id: number;
  message: string;
  tone?: 'info' | 'success' | 'warning' | 'danger';
  action?: ToastAction;
}

let toastSeq = 0;
const toastSubscribers = new Set<(item: ToastItem) => void>();

export function showToast(message: string, tone: ToastItem['tone'] = 'info', action?: ToastAction) {
  const item: ToastItem = { id: ++toastSeq, message, tone, action };
  toastSubscribers.forEach((fn) => fn(item));
}

interface ToastGroup {
  id: number;
  updated: number;
  entries: ToastItem[];
  signal: AbortSignal;
}

function enqueueToast(previous: ToastGroup[], item: ToastItem, updated: number, signal: AbortSignal, held: Set<number>) {
  const key = item.action?.replaceKey;
  const batch = item.action?.batch?.key;
  const queue: ToastGroup[] = [];
  let reuse: number | undefined;
  for (const group of previous) {
    const first = group.entries[0]!;
    if (!first.action && !item.action) continue;
    if (!key || !group.entries.some(entry => entry.action?.replaceKey === key)) {
      queue.push(group);
      continue;
    }
    const entries = group.entries.filter(entry => entry.action?.replaceKey !== key);
    if (entries.length) queue.push({ ...group, entries });
    else reuse = group.id;
  }
  // Keep the requested scope stable under a pointer or keyboard focus. A
  // status, a different action or a long pause starts a separate group.
  const tail = queue.at(-1);
  if (key && batch && tail && reuse === undefined && !held.has(tail.id) && tail.entries.length < 8 &&
      updated - tail.updated <= 3500 && tail.entries[0]?.action?.batch?.key === batch) {
    queue[queue.length - 1] = { ...tail, entries: [...tail.entries, item], updated };
  } else {
    queue.push({ id: reuse ?? item.id, updated, entries: [item], signal });
  }
  return queue;
}

async function performToastAction(group: ToastGroup) {
  const batch = group.entries[0]?.action?.batch;
  if (!batch) {
    await group.entries[0]?.action?.onAction();
    return;
  }
  if (group.signal.aborted) return;
  if (batch.perform) {
    try { await batch.perform(group.entries.map(entry => entry.action!)); }
    catch (reason) {
      const count = group.entries.length;
      if (!group.signal.aborted) showToast(batch.failure(count, reason, count), 'danger');
    }
    return;
  }
  let failures = 0;
  let lastError: unknown;
  for (const entry of group.entries) {
    if (group.signal.aborted) return;
    try { await entry.action?.onAction(); }
    catch (reason) { failures++; lastError = reason; }
  }
  if (failures && !group.signal.aborted) showToast(batch.failure(failures, lastError, group.entries.length), 'danger');
}

function ToastNotice({ group, dismiss, hold }: {
  group: ToastGroup; dismiss: (group: ToastGroup) => void; hold: (id: number, active: boolean) => void;
}) {
  const item = group.entries[0]!;
  const count = group.entries.length;
  const batch = count > 1 ? item.action?.batch : undefined;
  const message = batch ? batch.message(count) : item.message;
  const label = batch ? batch.label(count) : item.action?.actionLabel;
  const [focused, setFocused] = useState(false);
  const [hovered, setHovered] = useState(false);
  useLayoutEffect(() => {
    hold(group.id, focused || hovered);
    return () => hold(group.id, false);
  }, [group.id, hold, focused, hovered]);
  useEffect(() => {
    if (focused || hovered) return;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const update = () => {
      clearTimeout(timer);
      if (!document.hidden) {
        timer = setTimeout(() => {
          if (!group.signal.aborted) {
            for (const entry of group.entries) entry.action?.onExpire?.();
          }
          dismiss(group);
        }, item.action ? 8000 : 3200);
      }
    };
    update();
    document.addEventListener('visibilitychange', update);
    return () => {
      clearTimeout(timer);
      document.removeEventListener('visibilitychange', update);
    };
  }, [item, group, dismiss, focused, hovered]);

  return (
    <div className={'toast-pill toast-' + (item.tone ?? 'info')}
      onFocus={() => setFocused(true)} onBlur={() => setFocused(false)}
      onPointerEnter={event => { if (event.pointerType !== 'touch') setHovered(true); }}
      onPointerLeave={() => setHovered(false)}>
      <span>{message}</span>
      {item.action && (
        <button type="button" className="toast-action"
          aria-label={label + ' · ' + message}
          onClick={event => {
            const fromKeyboard = event.detail === 0 && document.activeElement === event.currentTarget;
            const host = event.currentTarget.closest('.toast-host');
            dismiss(group);
            void performToastAction(group);
            if (fromKeyboard) requestAnimationFrame(() => {
              if (group.signal.aborted || document.activeElement !== document.body) return;
              (host?.querySelector<HTMLButtonElement>('.toast-action') ??
                document.getElementById('page-content'))?.focus({ preventScroll: true });
            });
          }}>
          {label}
        </button>
      )}
    </div>
  );
}

export function ToastHost() {
  const [items, setItems] = useState<ToastGroup[]>([]);
  const held = useRef(new Set<number>());
  const hold = useCallback((id: number, active: boolean) => {
    if (active) held.current.add(id);
    else held.current.delete(id);
  }, []);
  const dismiss = useCallback((group: ToastGroup) => {
    setItems(previous => previous.filter(current => current !== group));
  }, []);

  useEffect(() => {
    const context = new AbortController();
    const listener = (item: ToastItem) => {
      const now = performance.now();
      const snapshot = new Set(held.current);
      setItems(previous => enqueueToast(previous, item, now, context.signal, snapshot));
    };
    toastSubscribers.add(listener);
    return () => {
      context.abort();
      toastSubscribers.delete(listener);
    };
  }, []);

  // Only visible actions have a running timeout. Keep room for immediate feedback.
  const visible = items.filter(group => group.entries[0]?.action).slice(0, 2);
  const status = items.find(group => !group.entries[0]?.action);
  if (status) visible.push(status);
  return (
    <div className="toast-host" role="status" aria-live="polite">
      {visible.map(group => <ToastNotice key={group.id} group={group} dismiss={dismiss} hold={hold} />)}
    </div>
  );
}
