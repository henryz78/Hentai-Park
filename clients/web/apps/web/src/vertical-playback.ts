import { useEffect, useRef } from 'react';

type Direction = -1 | 1;
const wheelGestures = new WeakMap<Element, {time:number; delta:number; stepped:boolean}>();
type Change = (direction: Direction, video: HTMLVideoElement, ended: boolean) => void;

// Both feeds and episode readers own one stage. Ignore preloaded players, controls,
// cross-axis seeking, multi-touch zoom and the inertial tail of a wheel gesture.
export function useVerticalPlayback(enabled: boolean, change: Change, repeat = false) {
  const host = useRef<HTMLElement>(null);
  const latest = useRef({change, repeat});
  latest.current = {change, repeat};
  useEffect(() => {
    const root = host.current;
    if (!enabled || !root) return;
    const stage = root.closest('.watch-host') ?? root;
    const wheel = wheelGestures.get(stage) ?? {time: 0, delta: 0, stepped: false};
    wheelGestures.set(stage, wheel);
    const current = () => {
      if (document.hidden || root.closest('[inert],[hidden]') || [...document.querySelectorAll('dialog[open]')].some(d=>!d.contains(root))) return;
      const video = [...root.querySelectorAll('video')].find(v => !v.closest('[hidden]'));
      if (!video || video.closest('.media-surface')?.querySelector('.media-settings:not([hidden])')) return;
      return video;
    };
    const ended = (event: Event) => {
      const video = current();
      if (!video || event.target !== video || drag) return;
      if (latest.current.repeat) {
        video.currentTime = 0;
        void video.play().catch(() => {});
      } else latest.current.change(1, video, true);
    };
    const key = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.isComposing || event.repeat || event.ctrlKey || event.altKey ||
          event.metaKey || event.shiftKey || !(event.target instanceof Element) ||
          event.target.closest('button,a,input,textarea,select,[role=slider],[contenteditable=true]')) return;
      const video = current();
      if (!video || !['ArrowUp','ArrowDown','PageUp','PageDown'].includes(event.key)) return;
      event.preventDefault();
      latest.current.change(event.key.endsWith('Up') ? -1 : 1, video, false);
    };
    const scroll = (event: WheelEvent) => {
      const video = current();
      if (!video || video.controls || event.target !== video || event.ctrlKey || event.altKey || event.metaKey || event.shiftKey ||
          Math.abs(event.deltaY) <= Math.abs(event.deltaX)) return;
      event.preventDefault();
      const state = wheel;
      const delta = event.deltaY * (event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? innerHeight : 1);
      if (event.timeStamp - state.time > 200 || state.delta * delta < 0) {
        state.stepped = false;
        state.delta = 0;
      }
      state.time = event.timeStamp;
      state.delta += delta;
      if (state.stepped || Math.abs(state.delta) < 60) return;
      state.stepped = true;
      latest.current.change(delta < 0 ? -1 : 1, video, false);
    };
    let drag: {video: HTMLVideoElement; id: number; x: number; y: number; at: number; vertical: boolean} | undefined;
    const reset = () => {
      if (drag?.vertical) {
        const {video} = drag;
        const translate = video.style.translate;
        video.style.removeProperty('translate');
        if (translate && !matchMedia('(prefers-reduced-motion: reduce)').matches)
          video.animate([{translate}, {translate:'0 0'}], {duration: 155, easing:'ease-out'});
      }
      drag = undefined;
    };
    const down = (event: PointerEvent) => {
      reset();
      const video = current();
      if (event.pointerType === 'touch' && (document.fullscreenElement || stage.hasAttribute('data-viewport-playback')) && event.clientY < 56) return;
      if (!video || video.controls || !event.isPrimary || event.button !== 0 || video !== event.target) return;
      drag = {video, id:event.pointerId, x:event.clientX, y:event.clientY, at:event.timeStamp, vertical:false};
    };
    const move = (event: PointerEvent) => {
      if (!drag || event.pointerId !== drag.id) return;
      const dy = event.clientY - drag.y, dx = event.clientX - drag.x;
      if (!drag.vertical) {
        if (Math.hypot(dx,dy) < 12) return;
        if (Math.abs(dy) <= Math.abs(dx) * 1.5 || event.timeStamp - drag.at > 450) return reset();
        drag.vertical = true;
      }
      if (!matchMedia('(prefers-reduced-motion: reduce)').matches)
        drag.video.style.translate = '0 ' + Math.max(-160, Math.min(160, dy * 0.7)) + 'px';
    };
    const up = (event: PointerEvent) => {
      if (!drag || event.pointerId !== drag.id) return;
      move(event);
      if (!drag) return;
      const dy = event.clientY - drag.y, video = drag.video;
      const step = drag.vertical && Math.abs(dy) >= Math.min(84, Math.max(44, video.clientHeight * 0.15));
      reset();
      if (step && video === current()) latest.current.change(dy < 0 ? 1 : -1, video, false);
    };
    root.addEventListener('keydown', key);
    root.addEventListener('wheel', scroll, {passive:false});
    root.addEventListener('ended', ended, true);
    root.addEventListener('pointerdown', down, true);
    root.addEventListener('pointermove', move, true);
    root.addEventListener('pointerup', up, true);
    root.addEventListener('pointercancel', reset, true);
    root.addEventListener('lostpointercapture', reset, true);
    return () => {
      reset();
      root.removeEventListener('keydown', key);
      root.removeEventListener('wheel', scroll);
      root.removeEventListener('ended', ended, true);
      root.removeEventListener('pointerdown', down, true);
      root.removeEventListener('pointermove', move, true);
      root.removeEventListener('pointerup', up, true);
      root.removeEventListener('pointercancel', reset, true);
      root.removeEventListener('lostpointercapture', reset, true);
    };
  }, [enabled]);
  return host;
}
