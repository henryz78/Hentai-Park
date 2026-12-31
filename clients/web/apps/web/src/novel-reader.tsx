import { timelineStyle, useSeekPreview } from './seek-preview.js';
import { acceptsReaderKey } from './reader-input.js';
import { ownMediaControls } from './media-session.js';
import { uuid } from './uuid.js';
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { createPortal } from 'react-dom';
import { confirmAction, showToast } from '@hentai-park/design-system';
import { request } from './api.js';
import { t, useLanguage } from './i18n.js';
import { translateContent } from './content-translation.js';
import { readingPageLabel } from './reading-progress.js';
import { SelectedTextTranslation, TranslateText } from './language-tools.js';
import { novelSpeechPosition, novelSpeechSegment, safeTextOffset as safeOffset, validNovelSpeechRate } from './novel-speech.js';
import { usePreferences, useWakeLock } from './preferences.js';
import { ReaderOrientation } from './reader-orientation.js';
import { ReaderTools } from './reader-tools.js';
import { NovelNoteEditor } from './novel-note-editor.js';
import { useReadingChrome } from './reading-chrome.js';

interface NovelReaderProps {
  reader: {
    source: string;
    workId: string;
    chapterId: string;
    workTitle?: string;
    title?: string;
    paragraphs?: string[];
    content?: string;
    textLength?: number;
    language?: string;
    offlineContent?: unknown;
  };
  initialOffset: number;
  onOffsetChange: (offset: number) => void;
  adjacent?: {previous?: string; next?: string};
  navigate?: (href: string) => void;
}
interface Note {
  id: string;
  offset: number;
  endOffset?: number;
  quote: string;
  note?: string;
  bookmark?: boolean;
  version: number;
}

function detectUtteranceLang(sample: string, declared?: string): string {
  if (declared) return declared;
  if (/[\u3040-\u30ff]/.test(sample)) return 'ja-JP';
  if (/[\uac00-\ud7af]/.test(sample)) return 'ko-KR';
  if (/[\u0600-\u06ff]/.test(sample)) return 'ar';
  if (/[\u0400-\u04ff]/.test(sample)) return 'ru-RU';
  if (/[\u4e00-\u9fff]/.test(sample)) return 'zh-CN';
  return 'en-US';
}

// Progress and notes always use source UTF-16 positions. A translation can be longer or shorter.
function mappedOffset(offset: number, from: number, to: number) {
  if (from === 0) return 0;
  return Math.floor(Math.min(from, Math.max(0, offset)) * to / from);
}

function useChapterTranslation(paragraphs: string[], title: string | undefined, language: string,
  active: boolean, anchor: number) {
  const source = useMemo(() => ({ paragraphs, title, language }), [paragraphs, title, language]);
  const [result, setResult] = useState<{source: typeof source; values: Map<number, {text: string; done: boolean}>}>();
  const values = result?.source === source ? result.values : undefined;
  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    const signal = controller.signal;
    const translate = async (index: number, text?: string) => {
      if (!text?.trim() || values?.get(index)?.done || signal.aborted) return;
      try {
        await translateContent(text, language, signal, (prefix, consumed) => {
          const value = {text: prefix + text.slice(consumed), done: consumed === text.length};
          if (!signal.aborted) setResult(last => ({
            source, values: new Map(last?.source === source ? last.values : []).set(index, value),
          }));
        });
      } catch { /* Keep the original on screen. The service retains completed chunks. */ }
    };
    void translate(-1, title);
    void (async () => {
      // Start at the reading position. Bound prefetch even for chapters with many short lines.
      let remaining = 2400;
      for (let i = anchor; i < paragraphs.length && i < anchor + 24 && remaining > 0 && !signal.aborted; i++) {
        await translate(i, paragraphs[i]);
        remaining -= paragraphs[i].length + 2;
      }
    })();
    return () => controller.abort();
  }, [source, active, anchor]);

  const displayed = useMemo(() => active && values
    ? paragraphs.map((text, i) => values.get(i)?.text ?? text) : paragraphs, [active, values, paragraphs]);
  return {displayed, chapterTitle: active ? values?.get(-1)?.text ?? title : title};
}

function renderHighlightedParagraph(
  text: string,
  paraStart: number,
  original: string,
  notes: Note[],
  onClickNote: (note: Note) => void,
): ReactNode {
  const paraEnd = paraStart + original.length;
  const displayOffset = (offset: number) => safeOffset(text, mappedOffset(offset, original.length, text.length));
  const spans = notes
    .filter((n) => !n.bookmark && (n.endOffset ?? n.offset) > paraStart && n.offset < paraEnd)
    .map((n) => ({
      note: n,
      start: displayOffset(n.offset - paraStart),
      end: displayOffset((n.endOffset ?? n.offset + n.quote.length) - paraStart),
    }))
    .filter((s) => s.end > s.start)
    .sort((a, b) => a.start - b.start);

  if (!spans.length) return text;

  const out: ReactNode[] = [];
  let cursor = 0;
  spans.forEach((span, idx) => {
    if (span.start > cursor) out.push(text.slice(cursor, span.start));
    if (span.end > cursor) {
      const sliceStart = Math.max(cursor, span.start);
      out.push(
        <mark
          key={span.note.id + ':' + idx}
          className="novel-highlight-mark"
          title={span.note.note || t('点击查看标注')}
          onClick={(e) => {
            e.stopPropagation();
            onClickNote(span.note);
          }}
        >
          {text.slice(sliceStart, span.end)}
        </mark>,
      );
      cursor = span.end;
    }
  });
  if (cursor < text.length) out.push(text.slice(cursor));
  return out;
}

// A single source paragraph may occupy several columns. Use DOM ranges so inline
// highlights and surrogate pairs do not change the saved UTF-16 source offset.
function textBounds(paragraph: HTMLElement, offset: number) {
  const nodes = document.createTreeWalker(paragraph, NodeFilter.SHOW_TEXT);
  for (let node = nodes.nextNode(); node; node = nodes.nextNode()) {
    const text = node.textContent ?? '';
    if (offset < text.length) {
      const start = safeOffset(text, offset);
      const range = document.createRange();
      range.setStart(node, start);
      range.setEnd(node, start + ((text.codePointAt(start) ?? 0) > 0xffff ? 2 : 1));
      return range.getBoundingClientRect();
    }
    offset -= text.length;
  }
  return paragraph.getBoundingClientRect();
}

function firstVisibleOffset(paragraph: HTMLElement, before: (box: DOMRect) => boolean) {
  let low = 0, high = paragraph.textContent?.length ?? 0;
  if (!before(textBounds(paragraph, 0))) return 0;
  while (low < high) {
    const mid = Math.floor((low + high) / 2);
    if (before(textBounds(paragraph, mid))) low = mid + 1;
    else high = mid;
  }
  return low;
}

function chapterEdges() {
  return {
    start: window.scrollY <= 1,
    end: window.scrollY + window.innerHeight >= document.documentElement.scrollHeight - 1,
  };
}

export function NovelReader(props: NovelReaderProps) {
  const { source, workId, chapterId } = props.reader;
  // Pending saves and speech callbacks must keep the chapter that created them.
  return <ChapterReader key={JSON.stringify([source, workId, chapterId])} {...props} />;
}

function ChapterReader({ reader, initialOffset, onOffsetChange, adjacent, navigate }: NovelReaderProps) {
  const chrome = useReadingChrome();
  const panelFocus = useRef<HTMLElement | null>(null);
  const panelSelection = useRef<{ offset: number; endOffset: number; quote: string } | undefined>(undefined);
  const prefs = usePreferences();
  const p = prefs.settings;
  const paged = p.novelMode === 'paged';
  const viewport = useRef<HTMLDivElement>(null);
  const paginationNav = useRef<HTMLDivElement>(null);
  const [pageHeight, setPageHeight] = useState(320);
  const [edges, setEdges] = useState({ start: false, end: false });
  const [auto, setAuto] = useState(false);
  const [bilingualAll, setBilingualAll] = useState(false);
  const [showOriginal, setShowOriginal] = useState(false);
  const language = useLanguage();
  const [activeSelection, setActiveSelection] = useState<{ offset: number; endOffset: number; quote: string }>();

  useWakeLock(p.novelKeepScreenOn === true);

  useEffect(() => {
    if (prefs.ready) {
      setSize(Number(p.novelFontSize));
      setTheme(String(p.novelTheme));
    }
  }, [prefs.ready, p.novelFontSize, p.novelTheme]);

  const paragraphs = useMemo(
    () => reader.paragraphs ?? (reader.content ? [reader.content] : []),
    [reader.paragraphs, reader.content],
  );
  const body = useMemo(() => paragraphs.join('\n\n'), [paragraphs]);
  const [query, setQuery] = useState('');
  const matches = useMemo(() => {
    const term = query.trim();
    const hits: number[] = [];
    if (term) {
      const literal = new RegExp(term.replace(/[.*+?^{}$()|[\]\\]/g, '\\$&'), 'giu');
      for (const match of body.matchAll(literal)) {
        hits.push(match.index);
        if (hits.length >= 100) break;
      }
    }
    return hits;
  }, [body,query]);
  const automatic = !reader.offlineContent && p.contentTranslationEnabled === true && p.autoTranslateContent === true;
  const isRtlContent = useMemo(() => /[\u0600-\u06ff\u0590-\u05ff]/.test(body.slice(0, 600)), [body]);
  const [entryEdge] = useState(() => navigate ? history.state?.novelEdge : undefined);
  const entryOffset = entryEdge === 'end' ? body.length : entryEdge === 'start' ? 0 : initialOffset;
  const [position, setPosition] = useState({ page: 0, pages: 1, offset: entryOffset });
  const offsets = useMemo(() => {
    let n = 0;
    return paragraphs.map((para) => {
      const at = n;
      n += para.length + 2;
      return at;
    });
  }, [paragraphs]);

  const anchor = Math.max(0, offsets.findLastIndex(offset => offset <= position.offset));
  const { displayed, chapterTitle } = useChapterTranslation(
    paragraphs, reader.title, language, automatic && !showOriginal && !bilingualAll, anchor,
  );
  const sourceOffset = useCallback((el: HTMLElement, local: number) => {
    const i = Number(el.dataset.paragraph);
    const source = paragraphs[i] ?? '';
    return (offsets[i] ?? 0) + safeOffset(source, mappedOffset(local, el.textContent?.length ?? 0, source.length));
  }, [paragraphs, offsets]);

  const root = useRef<HTMLElement | null>(null);
  const save = useRef(onOffsetChange);
  const current = useRef(safeOffset(body, entryOffset));
  const restoring = useRef(true);
  const alive = useRef(true);
  save.current = onOffsetChange;

  const [noticeTarget, setNoticeTarget] = useState<'controls' | 'notes'>('controls');
  const [savedSize, setSize] = useState(22);
  const fontSeek = useSeekPreview(reader.chapterId, value => {
    setSize(value);
    void prefs.save({ novelFontSize: value });
  });
  const size = fontSeek.preview ?? savedSize;
  const [theme, setTheme] = useState('paper');
  const [notes, setNotes] = useState<Note[]>([]);
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);
  const [noteText, setNoteText] = useState('');
  const [speaking, setSpeaking] = useState(false);
  const [speechRate, setSpeechRate] = useState(1);
  const [rateBusy, setRateBusy] = useState(false);
  const [settingsReady, setSettingsReady] = useState(false);
  const settingsVersion = useRef<number | undefined>(undefined);
  const speechActive = useRef(false);
  const manualScroll = useRef(false);
  const speechDirty = useRef(false);
  const speechTimer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);

  useEffect(() => {
    const abort = new AbortController();
    void request<{ settings: Record<string, unknown>; version: number }>('/api/v1/settings', { signal: abort.signal })
      .then((value) => {
        if (abort.signal.aborted) return;
        settingsVersion.current = value.version;
        setSpeechRate(validNovelSpeechRate(value.settings.novelSpeechRate) ? value.settings.novelSpeechRate : 1);
        setSettingsReady(true);
      })
      .catch(() => {
        if (!abort.signal.aborted) setNotice(t('朗读设置读取失败，请刷新后重试。'));
      });
    return () => abort.abort();
  }, []);

  const path = '/api/v1/novel-notes/' + [reader.source, reader.workId, reader.chapterId].map(encodeURIComponent).join('/');
  const refresh = useCallback(
    async (signal?: AbortSignal) => {
      const value = await request<{ items: Note[] }>(path, { signal });
      if (!signal?.aborted) setNotes(value.items);
    },
    [path],
  );

  useEffect(() => {
    alive.current = true;
    const abort = new AbortController();
    void refresh(abort.signal).catch((error) => {
      if (!abort.signal.aborted) setNotice(t('笔记读取失败：') + String(error.message));
    });
    return () => {
      alive.current = false;
      abort.abort();
    };
  }, [refresh]);

  // Remember the line's screen position as well as its original UTF-16 offset.
  const lineTop = useRef(80);
  const boundsAt = useCallback(
    (value: number) => {
      let index = offsets.findLastIndex((at) => at <= value);
      if (index < 0) index = 0;
      const paragraph = root.current?.querySelector<HTMLElement>('[data-paragraph="' + index + '"]');
      if (!paragraph) return;
      const length = paragraph.textContent?.length ?? 0;
      const local = mappedOffset(value - offsets[index]!, paragraphs[index]?.length ?? 0, length);
      return textBounds(paragraph, Math.min(local, Math.max(0, length - 1)));
    },
    [offsets, paragraphs],
  );

  const locate = useCallback(
    (offset: number) => {
      manualScroll.current = false;
      const value = safeOffset(body, offset);
      current.current = value;
      lineTop.current = 80;
      if (!paged && value === 0) {
        window.scrollTo({ top: 0, behavior: 'instant' });
        return;
      }
      const box = boundsAt(value);
      if (!box) return;
      if (paged && viewport.current) {
        const view = viewport.current;
        const stride = view.clientWidth + 32;
        const frame = view.getBoundingClientRect();
        const rtl = getComputedStyle(view).direction === 'rtl';
        const distance = rtl ? frame.right - box.right : box.left - frame.left;
        const page = Math.floor((Math.abs(view.scrollLeft) + distance + 1) / stride);
        view.scrollTo({
          left: (rtl ? -1 : 1) * (value === body.length && value > 0 ? view.scrollWidth : Math.max(0,page) * stride),
          behavior: 'instant',
        });
      } else {
        window.scrollBy({ top: box.top - 80, behavior: 'instant' });
      }
    },
    [body, boundsAt, paged],
  );

  useLayoutEffect(() => {
    restoring.current = true;
    const frame = requestAnimationFrame(() => {
      locate(current.current);
      if (entryEdge && history.state?.novelEdge === entryEdge) {
        const state = { ...history.state };
        delete state.novelEdge;
        history.replaceState(state, '');
        save.current(current.current);
      }
      restoring.current = false;
    });
    return () => cancelAnimationFrame(frame);
  }, [locate, entryEdge]);

  // Translation can rewrap the current paragraph without resizing the viewport.
  // Correct the geometry without treating the adjustment as user progress.
  useLayoutEffect(() => {
    const article = root.current;
    if (paged || !article) return;
    const align = () => {
      if (restoring.current || !current.current || article.closest('[inert],[hidden]') ||
          !article.getClientRects().length) return;
      const box = boundsAt(current.current);
      if (!box || !box.height) return;
      const delta = box.top - lineTop.current;
      if (Math.abs(delta) < 1) return;
      manualScroll.current = false;
      window.scrollBy({ top: delta, behavior: 'instant' });
    };
    align();
    const observer = new ResizeObserver(align);
    observer.observe(article);
    return () => observer.disconnect();
  }, [paged, boundsAt, displayed, chapterTitle, bilingualAll, size, p.novelLineHeight,
    p.novelLetterSpacing, p.novelMargin, p.novelParagraphGap, p.novelFont, p.novelBold, p.novelIndent, p.novelJustify]);

  useEffect(() => {
    let timer: ReturnType<typeof setTimeout> | undefined;
    let dirty = false;
    const sample = () => {
      if (paged || !manualScroll.current || speechActive.current || restoring.current || document.hidden ||
        !root.current || root.current.closest('[inert],[hidden]') || document.querySelector('dialog[open]')) return;
      const candidates = root.current.querySelectorAll<HTMLElement>('[data-paragraph]');
      if (!candidates.length) return;
      let left = 0;
      let right = candidates.length;
      while (left < right) {
        const mid = Math.floor((left + right) / 2);
        if (candidates[mid]!.getBoundingClientRect().bottom <= 100) left = mid + 1;
        else right = mid;
      }
      const pNode = candidates[Math.min(left, candidates.length - 1)]!;
      const local = firstVisibleOffset(pNode, box => box.bottom <= 100);
      const next = sourceOffset(pNode, local);
      lineTop.current = textBounds(pNode, local).top;
      if (next !== current.current) {
        current.current = next;
        setPosition((old) => ({ ...old, offset: next }));
        dirty = true;
      }
    };
    const persist = () => {
      if (dirty) {
        dirty = false;
        save.current(current.current);
      }
    };
    // A focused link keeps its native PageDown handling. Only actual document motion counts.
    let lastY = window.scrollY;
    const mark = (event: Event) => {
      const target = event.target instanceof Element ? event.target : undefined;
      if (document.hidden || !root.current || root.current.closest('[inert],[hidden]') ||
          document.querySelector('dialog[open],[aria-modal="true"]:not([hidden])') ||
          target?.closest('input,select,textarea,[contenteditable],dialog,[role="slider"],.mobile-reading-panel,.reader-tools-body')) {
        manualScroll.current = false;
        return;
      }
      if (event instanceof KeyboardEvent) {
        manualScroll.current = !event.defaultPrevented && !event.isComposing && !event.ctrlKey &&
          !event.metaKey && !event.altKey && !(event.key === ' ' && target?.closest('button,summary')) &&
          ['ArrowUp', 'ArrowDown', 'PageUp', 'PageDown', 'Home', 'End', ' '].includes(event.key);
        return;
      }
      manualScroll.current = event.type === 'wheel' || event.type === 'touchmove' ||
        (event instanceof PointerEvent && (event.button === 1 || event.clientX >= document.documentElement.clientWidth));
    };
    const schedule = () => {
      if (paged || window.scrollY === lastY) return;
      lastY = window.scrollY;
      sample();
      if (timer) clearTimeout(timer);
      timer = setTimeout(() => {
        manualScroll.current = false;
        persist();
      }, 200);
    };
    const flush = () => {
      if (timer) clearTimeout(timer);
      if (window.scrollY !== lastY) sample();
      persist();
    };
    window.addEventListener('wheel', mark, { passive: true });
    window.addEventListener('pointerdown', mark, { passive: true });
    window.addEventListener('touchmove', mark, { passive: true });
    window.addEventListener('keydown', mark);
    window.addEventListener('scroll', schedule, { passive: true });
    window.addEventListener('pagehide', flush);
    return () => {
      flush();
      window.removeEventListener('wheel', mark);
      window.removeEventListener('pointerdown', mark);
      window.removeEventListener('touchmove', mark);
      window.removeEventListener('keydown', mark);
      window.removeEventListener('scroll', schedule);
      window.removeEventListener('pagehide', flush);
    };
  }, [body, sourceOffset, paged]);

  useLayoutEffect(() => {
    const view = viewport.current;
    const nav = paginationNav.current;
    if (!paged || chrome.mobile || !view || !nav) return;
    const measure = () => {
      const top = view.getBoundingClientRect().top + window.scrollY;
      const navStyle = getComputedStyle(nav);
      const reserved =
        nav.getBoundingClientRect().height + parseFloat(navStyle.marginTop || '0') + parseFloat(navStyle.marginBottom || '0') + 24;
      setPageHeight(Math.max(160, Math.floor(window.innerHeight - top - reserved)));
    };
    const observer = new ResizeObserver(measure);
    observer.observe(view.parentElement!);
    observer.observe(nav);
    window.addEventListener('resize', measure);
    measure();
    return () => {
      observer.disconnect();
      window.removeEventListener('resize', measure);
    };
  }, [paged, chrome.mobile]);

  useLayoutEffect(() => {
    if (paged) return;
    const measure = () => {
      const next = chapterEdges();
      setEdges(old => old.start === next.start && old.end === next.end ? old : next);
    };
    const observer = new ResizeObserver(measure);
    observer.observe(document.body);
    window.addEventListener('scroll', measure, { passive: true });
    window.addEventListener('resize', measure);
    measure();
    return () => {
      observer.disconnect();
      window.removeEventListener('scroll', measure);
      window.removeEventListener('resize', measure);
    };
  }, [paged]);

  const turn = (direction: number) => {
    const view = viewport.current;
    if (!view) return;
    const previous = direction < 0;
    const atEdge = paged
      ? previous ? Math.abs(view.scrollLeft) < 1 : Math.abs(view.scrollLeft) + view.clientWidth >= view.scrollWidth - 1
      : chapterEdges()[previous ? 'start' : 'end'];
    if (atEdge) {
      const target = previous ? adjacent?.previous : adjacent?.next;
      if (target && navigate) {
        navigate(target);
        if (location.pathname === target) {
          history.replaceState({ ...history.state, novelEdge: previous ? 'end' : 'start' }, '');
        }
      }
      return;
    }
    manualScroll.current = true;
    const behavior = p.novelAnimate && !matchMedia('(prefers-reduced-motion: reduce)').matches ? 'smooth' : 'instant';
    if (paged) {
      const sign = getComputedStyle(view).direction === 'rtl' ? -1 : 1;
      view.scrollBy({ left: sign * direction * (view.clientWidth + 32), behavior });
    } else {
      window.scrollBy({ top: direction * innerHeight * 0.85, behavior });
    }
  };

  useEffect(() => {
    const view = viewport.current;
    if (!view || !paged) return;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const sample = () => {
      const stride = view.clientWidth + 32;
      const page = Math.round(Math.abs(view.scrollLeft) / stride);
      const pages = Math.max(1, Math.ceil((view.scrollWidth + 32) / stride));
      let value = current.current;
      const frame = view.getBoundingClientRect();
      const rtl = getComputedStyle(view).direction === 'rtl';
      const before = (box: DOMRect) => rtl ? box.left >= frame.right - 1 : box.right <= frame.left + 1;
      for (const paragraph of root.current?.querySelectorAll<HTMLElement>('[data-paragraph]') ?? []) {
        if (!before(paragraph.getBoundingClientRect())) {
          value = sourceOffset(paragraph, firstVisibleOffset(paragraph, before));
          break;
        }
      }
      setPosition({ page, pages, offset: value });
      if (manualScroll.current && !restoring.current && value !== current.current) {
        current.current = value;
        save.current(value);
      }
    };
    const schedule = () => {
      if (timer) clearTimeout(timer);
      timer = setTimeout(sample, 120);
    };
    const observer = new ResizeObserver(() => {
      locate(current.current);
      schedule();
    });
    observer.observe(view);
    view.addEventListener('scroll', schedule);
    schedule();
    return () => {
      observer.disconnect();
      view.removeEventListener('scroll', schedule);
      if (timer) clearTimeout(timer);
    };
  }, [paged, body, displayed, chapterTitle, bilingualAll, sourceOffset, locate, size, p.novelLineHeight,
    p.novelLetterSpacing, p.novelMargin, p.novelParagraphGap, p.novelFont, p.novelBold, p.novelIndent, p.novelJustify]);

  useEffect(() => {
    if (!auto || paged) {
      setAuto(false);
      return;
    }
    let frame = 0;
    let last = 0;
    let fractionalPixels = 0;
    const tick = (time: number) => {
      if (!document.hidden && !chrome.open && !root.current?.closest('[inert]')) {
        if (last) {
          manualScroll.current = true;
          fractionalPixels += (Number(p.novelAutoScroll) * Math.min(time - last, 100)) / 1000;
          const pixels = Math.floor(fractionalPixels);
          if (pixels > 0) {
            window.scrollBy({ top: pixels, behavior: 'instant' });
            fractionalPixels -= pixels;
          }
        }
        last = time;
        if ((root.current?.getBoundingClientRect().bottom ?? Infinity) < innerHeight) {
          setAuto(false);
          return;
        }
      } else last = 0;
      frame = requestAnimationFrame(tick);
    };
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
  }, [auto, paged, p.novelAutoScroll, chrome.open]);
  useEffect(() => {
    const stop = () => setAuto(false);
    window.addEventListener('hp:app-locked', stop);
    return () => window.removeEventListener('hp:app-locked', stop);
  }, []);

  useEffect(() => {
    const key = (event: KeyboardEvent) => {
      if ((chrome.mobile && chrome.open) || !acceptsReaderKey(event, root.current)) {
        return;
      }
      if (['PageDown', 'PageUp', 'ArrowRight', 'ArrowLeft'].includes(event.key)) {
        event.preventDefault();
        turn(event.key === 'PageDown' || event.key === 'ArrowRight' ? 1 : -1);
      }
    };
    window.addEventListener('keydown', key);
    return () => window.removeEventListener('keydown', key);
  }, [chrome.mobile, chrome.open, paged, p.novelAnimate, adjacent, navigate]);

  const selected = useCallback(() => {
    const selection = window.getSelection();
    if (!selection?.rangeCount || selection.isCollapsed) return undefined;
    const range = selection.getRangeAt(0);
    if (!root.current?.contains(range.startContainer) || !root.current.contains(range.endContainer)) return undefined;
    const point = (node: Node, offset: number) => {
      const element = node.nodeType === Node.ELEMENT_NODE ? (node as Element) : node.parentElement;
      const pNode = element?.closest<HTMLElement>('[data-paragraph]');
      if (!pNode) return undefined;
      const prefix = document.createRange();
      prefix.selectNodeContents(pNode);
      prefix.setEnd(node, offset);
      return sourceOffset(pNode, prefix.toString().length);
    };
    const a = point(range.startContainer, range.startOffset);
    const b = point(range.endContainer, range.endOffset);
    if (a === undefined || b === undefined || a === b) return undefined;
    const start = safeOffset(body, Math.min(a, b));
    const end = safeOffset(body, Math.max(a, b));
    if (end <= start) return undefined;
    const quote = body.slice(start, end);
    return { offset: start, endOffset: end, quote: displayed === paragraphs ? quote : selection.toString() };
  }, [body, sourceOffset, displayed, paragraphs]);

  useEffect(() => {
    const onSelChange = () => {
      setActiveSelection(selected());
    };
    document.addEventListener('selectionchange', onSelChange);
    return () => document.removeEventListener('selectionchange', onSelChange);
  }, [selected]);

  const add = async (bookmark: boolean, explicitSelection = activeSelection) => {
    setNoticeTarget(bookmark ? 'controls' : 'notes');
    const selection = bookmark ? undefined : explicitSelection ?? selected() ?? (chrome.mobile ? panelSelection.current : undefined);
    if (!bookmark && !selection) {
      setNotice(t('请先选择正文中的文字。'));
      return;
    }
    const offset = selection?.offset ?? safeOffset(body, current.current);
    const endOffset = selection?.endOffset ?? safeOffset(body, offset + 100);
    setBusy(true);
    setNotice('');
    try {
      await request(path, {
        method: 'POST',
        body: JSON.stringify({
          offset,
          endOffset,
          quote: body.slice(offset, endOffset),
          note: noteText,
          bookmark,
          requestKey: uuid(),
        }),
      });
      await refresh();
      setNoteText('');
      panelSelection.current = undefined;
      window.getSelection()?.removeAllRanges();
      setActiveSelection(undefined);
      showToast(bookmark ? t('书签已保存。') : t('标注已保存。'), 'success');
    } catch (error) {
      setNotice(t('保存失败：') + String((error as Error).message));
    } finally {
      if (alive.current) setBusy(false);
    }
  };

  const remove = async (id: string) => {
    const selectedNote = notes.find((note) => note.id === id);
    if (!selectedNote) return;
    const ok = await confirmAction({
      title: t('删除此') + t(selectedNote.bookmark ? '书签' : '标注') + '？',
      description: selectedNote.quote.slice(0, 120),
      confirmLabel: t('删除'),
      danger: true,
    });
    if (!ok) return;
    setNoticeTarget('notes');
    setBusy(true);
    try {
      const note = notes.find((n) => n.id === id);
      if (!note) throw Error(t('标注已变化，请刷新后重试。'));
      await request('/api/v1/novel-notes/' + encodeURIComponent(id), {
        method: 'DELETE',
        body: JSON.stringify({ version: note.version, requestKey: uuid() }),
      });
      await refresh();
    } catch (error) {
      setNotice(t('删除失败：') + String((error as Error).message));
    } finally {
      setBusy(false);
    }
  };

  const speechGeneration = useRef(0);
  const flushSpeech = useCallback(() => {
    if (speechTimer.current) clearTimeout(speechTimer.current);
    speechTimer.current = undefined;
    if (speechDirty.current) {
      speechDirty.current = false;
      save.current(current.current);
    }
  }, []);
  const stopSpeech = useCallback(() => {
    speechGeneration.current++;
    speechActive.current = false;
    manualScroll.current = false;
    window.speechSynthesis?.cancel();
    flushSpeech();
    if (alive.current) setSpeaking(false);
  }, [flushSpeech]);

  useEffect(() => {
    const hidden = () => {
      if (document.hidden && p.voiceBackgroundPlayback !== true) stopSpeech();
    };
    document.addEventListener('visibilitychange', hidden);
    window.addEventListener('pagehide', stopSpeech);
    window.addEventListener('hp:stop-narration', stopSpeech);
    return () => {
      document.removeEventListener('visibilitychange', hidden);
      window.removeEventListener('pagehide', stopSpeech);
      window.removeEventListener('hp:stop-narration', stopSpeech);
      stopSpeech();
    };
  }, [stopSpeech, p.voiceBackgroundPlayback]);

  useEffect(() => {
    if (!speaking) return;
    return ownMediaControls({pause:stopSpeech, stop:stopSpeech});
  }, [speaking, stopSpeech]);

  const speak = () => {
    setNoticeTarget('controls');
    manualScroll.current = false;
    if (!window.speechSynthesis || typeof SpeechSynthesisUtterance !== 'function') {
      setNotice(t('此浏览器不提供朗读，可以继续阅读正文。'));
      return;
    }
    if (speechActive.current) {
      stopSpeech();
      return;
    }
    const generation = ++speechGeneration.current;
    speechActive.current = true;
    setSpeaking(true);
    const updatePos = (offset: number) => {
      if (generation !== speechGeneration.current || !alive.current) return;
      const next = safeOffset(body, offset);
      if (next !== current.current) {
        locate(next);
        speechDirty.current = true;
        if (!speechTimer.current) speechTimer.current = setTimeout(flushSpeech, 1000);
      }
    };
    const play = (offset: number) => {
      if (generation !== speechGeneration.current || !alive.current) return;
      const segment = novelSpeechSegment(paragraphs, offsets, body, offset);
      if (!segment) {
        updatePos(body.length);
        speechActive.current = false;
        setSpeaking(false);
        flushSpeech();
        return;
      }
      const original = paragraphs[segment.index], spoken = displayed[segment.index];
      const base = offsets[segment.index];
      const start = safeOffset(spoken, mappedOffset(segment.start - base, original.length, spoken.length));
      const utterance = new SpeechSynthesisUtterance(spoken.slice(start));
      utterance.lang = spoken !== original ? language : detectUtteranceLang(segment.text, reader.language);
      utterance.rate = speechRate;
      utterance.onboundary = (event) => updatePos(base + mappedOffset(
        novelSpeechPosition(start, utterance.text, event.charIndex), spoken.length, original.length));
      utterance.onend = () => {
        if (generation !== speechGeneration.current) return;
        updatePos(segment.end);
        play(offsets[segment.index + 1] ?? body.length);
      };
      utterance.onerror = () => {
        if (generation !== speechGeneration.current) return;
        speechActive.current = false;
        setSpeaking(false);
        flushSpeech();
        setNotice(t('朗读中断，请检查浏览器语音设置后重试。'));
      };
      window.speechSynthesis.speak(utterance);
    };
    play(current.current);
  };

  const saveRate = async () => {
    setNoticeTarget('controls');
    if (!validNovelSpeechRate(speechRate) || settingsVersion.current === undefined) return;
    setRateBusy(true);
    try {
      const result = await request<{ version: number }>('/api/v1/settings', {
        method: 'PATCH',
        body: JSON.stringify({ settings: { novelSpeechRate: speechRate }, version: settingsVersion.current, requestKey: uuid() }),
      });
      settingsVersion.current = result.version;
      setNotice(t('朗读速度已保存。'));
    } catch {
      try {
        settingsVersion.current = (await request<{ version: number }>('/api/v1/settings')).version;
      } catch {
        /* ignore */
      }
      setNotice(t('朗读速度保存失败，当前选择已保留，请重试。'));
    } finally {
      if (alive.current) setRateBusy(false);
    }
  };

  const colors =
    theme === 'dark' || (theme === 'system' && matchMedia('(prefers-color-scheme: dark)').matches)
      ? { background: '#10151f', color: '#f3f6fb' }
      : theme === 'paper'
        ? { background: '#f3e9d4', color: '#342c20' }
        : theme === 'green'
          ? { background: '#dce9d6', color: '#233020' }
          : { background: '#fff', color: '#17191d' };

  useEffect(() => {
    if (!chrome.mobile || !chrome.open) return;
    panelSelection.current = selected();
    panelFocus.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    return () => {
      const previous = panelFocus.current;
      if (previous?.isConnected) previous.focus({ preventScroll: true });
    };
  }, [chrome.mobile, chrome.open, selected]);

  const settingTools = (
    <>
      {prefs.error ? <p role="status">{prefs.error}</p> : null}
      <ReaderTools title={t('小说阅读设置')}>
        <label>{t('本章搜索')}<input type="search" value={query} maxLength={256} placeholder={t('搜索正文')}
          onChange={event=>setQuery(event.currentTarget.value)} /></label>
        {query.trim() && <div className="action-row">
          {matches.map(offset => <button key={offset} className="chip" onClick={()=>{
            if (chrome.mobile && chrome.open) chrome.toggle();
            locate(offset);
            save.current(offset);
          }}>{body.slice(Math.max(0,offset-8),offset+query.trim().length+12)}</button>)}
        </div>}
        <div className="reader-controls novel-settings-controls" style={{ color: 'inherit' }}>
          <label className="reader-control-group">
            {t('字号 ')}
            <input
              aria-label={t('小说字号')}
              type="range"
              min="12"
              max="42"
              value={size}
              aria-valuetext={size + ' px'}
              style={timelineStyle(size - 12, 30)}
              {...fontSeek.handlers}
            />
            <span>{size}px</span>
          </label>
          <label>
            {t('阅读主题 ')}
            <select
              value={theme}
              onChange={(e) => {
                setTheme(e.target.value);
                void prefs.save({ novelTheme: e.target.value });
              }}
            >
              <option value="white">{t('纸白')}</option>
              <option value="paper">{t('暖纸')}</option>
              <option value="dark">{t('夜间')}</option>
              <option value="green">{t('护眼绿')}</option>
              <option value="system">{t('跟随系统')}</option>
            </select>
          </label>
          {automatic && !bilingualAll ? (
            <button type="button" className="chip" onClick={() => { stopSpeech(); setShowOriginal((value) => !value); }}>
              {showOriginal ? t('显示译文') : t('显示原文')}
            </button>
          ) : null}
          {p.contentTranslationEnabled ? (
            <button
              type="button"
              className={`chip ${bilingualAll ? 'active' : ''}`}
              aria-pressed={bilingualAll}
              onClick={() => { stopSpeech(); setBilingualAll((v) => !v); }}
            >
              {t('全章双语对照')}
            </button>
          ) : null}
        </div>
        <details className="reader-task-group">
          <summary>{t('朗读')}</summary>
          <div className="reader-controls">
            <label className="novel-speech-setting">
              <span>{t('朗读速度（1×为标准）')}</span>
              <span className="reader-control-group">
                <input
                  aria-label={t('朗读速度')}
                  type="range"
                  min="0.5"
                  max="2"
                  step="0.1"
                  value={speechRate}
                  style={timelineStyle(speechRate - 0.5, 1.5)}
                  aria-valuetext={speechRate.toFixed(1) + '×'}
                  disabled={!settingsReady || rateBusy}
                  onChange={(event) => {
                    stopSpeech();
                    setSpeechRate(Number(event.target.value));
                  }}
                />
                <output>{speechRate.toFixed(1)}×</output>
              </span>
            </label>
            <button className="chip" disabled={!settingsReady || rateBusy} onClick={() => void saveRate()}>
              {t('保存朗读速度')}
            </button>
            <button className="chip" onClick={speak}>
              {speaking ? t('停止朗读') : t('从当前位置朗读')}
            </button>
          </div>
        </details>
        <details className="reader-task-group">
          <summary>{t('阅读辅助')}</summary>
          <div className="reader-controls novel-reading-actions">
            <ReaderOrientation value={p.novelOrientation} />
            {!auto ? (
              <button className="chip" disabled={paged} onClick={() => { stopSpeech(); setAuto(true); if (chrome.mobile && chrome.open) chrome.toggle(); }}>
                {t('开始自动滚动')}
              </button>
            ) : null}
            <button className="chip" onClick={() => void add(true)} disabled={busy}>
              {t('添加书签')}
            </button>
          </div>
          <a href="/settings?section=reading">{t('全部阅读设置')}</a>
        </details>
      </ReaderTools>
      {notice && noticeTarget === 'controls' ? (
        <p className="novel-feedback" role="status">
          {notice}
        </p>
      ) : null}
    </>
  );

  // Save the first visible character for resuming, but let the progress control reach the end.
  const atScrollEnd = !paged && edges.end && !edges.start;
  const percent = atScrollEnd ? 100 : Math.round((position.offset / Math.max(1, body.length)) * 100);
  const first = paged ? position.page === 0 : edges.start;
  const last = paged ? position.page >= position.pages - 1 : edges.end;
  const workHref = '/work/' + [reader.source, reader.workId].map(encodeURIComponent).join('/');
  const limit = paged ? Math.max(1, position.pages - 1) : 100;
  const seek = useSeekPreview(JSON.stringify([reader.chapterId, paged, limit]), val => {
    if (paged && viewport.current) {
      const stride = viewport.current.clientWidth + 32;
      manualScroll.current = true;
      const sign = getComputedStyle(viewport.current).direction === 'rtl' ? -1 : 1;
      viewport.current.scrollTo({ left: sign * val * stride, behavior: 'instant' });
    } else {
      const nextOffset = Math.round((val / 100) * body.length);
      locate(nextOffset);
      save.current(nextOffset);
      setPosition(old => ({ ...old, offset: nextOffset }));
    }
  });
  const target = seek.preview ?? (paged ? position.page : percent);
  const pageTools = (
    <div ref={paginationNav} className="reader-floating-bar">
      <div className="reader-seek-row">
        <button className="chip" disabled={first && !adjacent?.previous} onClick={() => turn(-1)}>
          {first && adjacent?.previous ? <><bdi aria-hidden="true">|◀</bdi>{t('上一章')}</> : t('上一页')}
        </button>
        <input
          type="range"
          aria-label={t('阅读进度跳转')}
          aria-valuetext={paged ? readingPageLabel(target, position.pages) : target + '%'}
          min={0}
          max={limit}
          disabled={paged && position.pages <= 1}
          value={target}
          style={timelineStyle(target, limit)}
          {...seek.handlers}
        />
        <span dir="ltr">{paged ? (target + 1) + ' / ' + position.pages : target + '%'}</span>
        {last && !adjacent?.next ? (
          <a className="chip navigation-link" href={workHref}>{t('作品详情')}</a>
        ) : (
          <button className="chip" onClick={() => turn(1)}>{last ? <>{t('下一章')}<bdi aria-hidden="true">▶|</bdi></> : t('下一页')}</button>
        )}
      </div>
      {!chrome.mobile && <SelectedTextTranslation />}
    </div>
  );

  const noteTools = (
    <>
      {p.autoTranslateContent && !p.contentTranslationEnabled ? (
        <a href="/settings?section=search">{t('在设置中开启内容翻译')}</a>
      ) : null}
      <details className="settings-panel novel-notes" style={{ marginTop: 32, color: 'var(--browse-text)', background: 'var(--browse-surface)' }}>
        <summary>
          {t('书签与标注（')}
          {notes.length}）
        </summary>
        <label>
          {t('标注备注 ')}
          <textarea aria-label={t('标注备注')} value={noteText} maxLength={4000} onChange={(e) => setNoteText(e.target.value)} />
        </label>
        <button className="chip" disabled={busy} onClick={() => void add(false)}>
          {t('保存所选文字标注')}
        </button>
        <ul>
          {notes.map((note) => (
            <li key={note.id}>
              <button
                className="chip"
                onClick={() => {
                  locate(note.offset);
                  save.current(note.offset);
                }}
              >
                {note.bookmark ? t('书签') : t('标注')}
                {t(' · 位置 ')}
                {note.offset}
              </button>
              <blockquote style={{ whiteSpace: 'pre-wrap' }}>{note.quote}</blockquote>
              {note.note ? <p>{note.note}</p> : null}
              {!note.bookmark && <NovelNoteEditor key={path + '/' + note.id} path={path} note={note} disabled={busy}
                onSaved={value=>setNotes(current=>current.map(row=>row.id===note.id?{...row,...value}:row))} reload={refresh}/>}
              <button className="chip danger-action" disabled={busy} onClick={() => void remove(note.id)}>
                {t('删除此')}
                {note.bookmark ? t('书签') : t('标注')}
              </button>
            </li>
          ))}
        </ul>
      </details>
      {notice && noticeTarget === 'notes' ? (
        <p className="novel-feedback" role="status">
          {notice}
        </p>
      ) : null}
    </>
  );

  return (
    <section
      className={'novel-reader' + (chrome.mobile ? ' novel-reader-mobile' : '')}
      data-reading-theme={theme}
      dir={isRtlContent ? 'rtl' : undefined}
      style={{
        ...colors,
        width: '100%',
        padding: chrome.mobile ? 20 : Number(p.novelMargin),
        filter: chrome.mobile ? undefined : `brightness(${1 - Number(p.novelDim)})`,
        borderRadius: chrome.mobile ? 0 : 16,
      }}
      aria-label={t('小说阅读器')}
    >
      {chrome.mobile ? null : (
        <>
          {settingTools}
          {p.novelShowStatus && !paged ? (
            <p className="novel-reading-status" role="status">
              {percent + '%'}
            </p>
          ) : null}
        </>
      )}

      <div
        ref={viewport}
        className={paged ? 'novel-pagination-viewport' : 'novel-scroll-viewport'}
        style={{
          ...(paged ? { maxWidth: '72ch', fontSize: size, marginInline: 'auto' } : {}),
          filter: chrome.mobile ? `brightness(${1 - Number(p.novelDim)})` : undefined,
        }}
        onClick={(event) => {
          if (window.getSelection()?.toString() || (event.target instanceof Element && event.target.closest('button,a,input,mark'))) {
            return;
          }
          const box = event.currentTarget.getBoundingClientRect();
          const fraction = (event.clientX - box.left) / box.width;
          if (p.novelTapToPage && fraction < 0.25) turn(-1);
          else if (p.novelTapToPage && fraction > 0.75) turn(1);
          else if (chrome.mobile) chrome.toggle();
        }}
      >
        <article
          ref={root}
          style={{
            maxWidth: paged ? undefined : '72ch',
            height: paged
              ? chrome.mobile
                ? 'calc(100dvh - 76px - env(safe-area-inset-top) - env(safe-area-inset-bottom))'
                : pageHeight
              : undefined,
            columnCount: paged ? 1 : undefined,
            columnGap: paged ? 32 : undefined,
            columnFill: paged ? 'auto' : undefined,
            margin: 'auto',
            fontSize: size,
            lineHeight: Number(p.novelLineHeight),
            letterSpacing: Number(p.novelLetterSpacing),
            fontFamily: p.novelFont === 'system' ? 'system-ui' : String(p.novelFont),
            fontWeight: p.novelBold ? 700 : 400,
            textAlign: p.novelJustify ? 'justify' : undefined,
            overflowWrap: 'anywhere',
          }}
        >
          <h1 style={{ fontSize: chrome.mobile ? 24 : '1.5em', lineHeight: 1.4 }}>{chapterTitle}</h1>
          {paragraphs.map((paragraph, index) => (
            <div key={index}>
              <p
                data-paragraph={index}
                style={{
                  whiteSpace: 'pre-wrap',
                  margin: `0 0 ${p.novelParagraphGap}px`,
                  textIndent: p.novelIndent ? '2em' : 0,
                }}
              >
                {renderHighlightedParagraph(displayed[index], offsets[index] ?? 0, paragraph, notes, (note) => {
                  showToast(note.note ? `${t('标注')}：${note.note}` : t('已高亮标注'));
                })}
              </p>
              {bilingualAll && p.contentTranslationEnabled && paragraph.trim() ? (
                <div className="novel-inline-translation">
                  <TranslateText text={paragraph} requested />
                </div>
              ) : null}
            </div>
          ))}
        </article>
      </div>

      {activeSelection ? (
        <div className="novel-selection-bar" role="group" aria-label={t('选区操作')}>
          <button type="button" disabled={busy} onClick={() => void add(false, activeSelection)}>
            {t('高亮标注')}
          </button>
          <button
            type="button"
            onClick={async () => {
              try {
                await navigator.clipboard.writeText(activeSelection.quote);
                showToast(t('已复制文字'), 'success');
              } catch {
                showToast(t('复制失败，请重试'), 'danger');
              }
            }}
          >
            {t('复制')}
          </button>
        </div>
      ) : null}

      {chrome.mobile ? (
        <>
          <div hidden={chrome.open} className="novel-mobile-status" role="group" style={{ background: colors.background, color: colors.color }} aria-label={t('阅读进度')}>
            <span>{chapterTitle}</span>
            {p.novelShowStatus ? (
              <span dir="ltr">{paged ? position.page + 1 + ' / ' + position.pages : percent + '%'}</span>
            ) : null}
          </div>
          <div
            hidden={!chrome.open}
            style={{ background: 'var(--browse-surface)', color: 'var(--browse-text)' }}
            className="mobile-reading-panel novel-mobile-panel"
            role="region"
            aria-label={t('阅读工具')}
            onKeyDown={(event) => {
              if (event.key === 'Escape') {
                event.preventDefault();
                event.stopPropagation();
                if (chrome.settings) chrome.toggleSettings();
                else chrome.toggle();
              }
            }}
          >
            {settingTools}
            <div hidden={chrome.settings}>{pageTools}</div>
            <div hidden={!chrome.settings}>
              {noteTools}
              <SelectedTextTranslation readSelection={() => panelSelection.current?.quote} />
            </div>
          </div>
        </>
      ) : (
        <>
          {pageTools}
          {noteTools}
        </>
      )}

      {speaking
        ? createPortal(
            <button className="chip novel-speech-stop" onClick={stopSpeech}>
              {t('停止朗读')}
            </button>,
            document.body,
          )
        : null}
      {auto
        ? createPortal(
            <button className="chip novel-autoscroll-stop" onClick={() => setAuto(false)}>
              {t('停止自动滚动')}
            </button>,
            document.body,
          )
        : null}
    </section>
  );
}
