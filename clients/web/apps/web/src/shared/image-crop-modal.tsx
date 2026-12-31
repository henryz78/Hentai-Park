import { NumberField } from './number-field.js';
import { useEffect, useRef, useState } from 'react';
import { AdaptiveSheet } from '@hentai-park/design-system';
import { t } from '../i18n.js';
import { useBackDismissable } from '../native.js';

type CropRect = { x: number; y: number; w: number; h: number };

type Corner = 'nw' | 'ne' | 'sw' | 'se';
const clamp = (value: number, max: number) => Math.max(0, Math.min(value, max));

// Size from the opposite corner in normalized image space. Scale both axes
// together when a locked selection touches an image boundary.
function resized(x: number, y: number, dx: number, dy: number, ratio: number | null): CropRect {
  const limitX = dx < 0 ? x : 1 - x;
  const limitY = dy < 0 ? y : 1 - y;
  let w = Math.min(limitX, Math.abs(dx));
  let h = Math.min(limitY, Math.abs(dy));
  if (ratio) {
    h = Math.min(limitY, limitX / ratio, Math.max(h, w / ratio));
    w = h * ratio;
  }
  return {x: dx < 0 ? x - w : x, y: dy < 0 ? y - h : y, w, h};
}

export function ImageCropModal({
  file,
  open,
  onCancel,
  onConfirm,
}: {
  file: File | undefined;
  open: boolean;
  onCancel: () => void;
  onConfirm: (cropped: File) => void;
}) {
  const [previewUrl, setPreviewUrl] = useState<string>();
  const [rect, setRect] = useState<CropRect>({ x: 0, y: 0, w: 1, h: 1 });
  const [aspect, setAspect] = useState<'free' | '1:1' | '4:3' | '16:9'>('free');
  const [failed, setFailed] = useState(false);
  const [saving, setSaving] = useState(false);
  const attempt = useRef(0);
  const cancel = () => {
    attempt.current++;
    onCancel();
  };
  const [dimensions, setDimensions] = useState({w: 0, h: 0});
  const imgRef = useRef<HTMLImageElement>(null);
  const dragStart = useRef<{ id: number; x: number; y: number; before: CropRect; mode: Corner | "draw" | "move" } | null>(null);

  useBackDismissable(open, cancel);

  useEffect(() => {
    if (!file || !open) {
      setPreviewUrl(undefined);
      return;
    }
    const url = URL.createObjectURL(file);
    setDimensions({w: 0, h: 0});
    setPreviewUrl(url);
    setSaving(false);
    setFailed(false);
    setAspect('free');
    dragStart.current = null;
    setRect({ x: 0, y: 0, w: 1, h: 1 });
    return () => {
      attempt.current++;
      URL.revokeObjectURL(url);
    };
  }, [file, open]);

  const applyAspect = (next: 'free' | '1:1' | '4:3' | '16:9') => {
    setAspect(next);
    if (next === 'free') return;
    const img = imgRef.current;
    const imgRatio = img && img.naturalHeight ? img.naturalWidth / img.naturalHeight : 1;
    const targetRatio = next === '1:1' ? 1 : next === '4:3' ? 4 / 3 : 16 / 9;
    if (imgRatio > targetRatio) {
      const w = targetRatio / imgRatio;
      setRect({ x: (1 - w) / 2, y: 0, w, h: 1 });
    } else {
      const h = imgRatio / targetRatio;
      setRect({ x: 0, y: (1 - h) / 2, w: 1, h });
    }
  };

  const ratio = aspect === 'free' ? null : rect.w / rect.h;
  const edges = [
    [t('左边界'), rect.x, dimensions.w],
    [t('上边界'), rect.y, dimensions.h],
    [t('右边界'), rect.x + rect.w, dimensions.w],
    [t('下边界'), rect.y + rect.h, dimensions.h],
  ] as const;
  function adjustEdge(edge: number, value: number) {
    const {x, y, w, h} = rect;
    const horizontal = edge === 0 || edge === 2;
    const originX = edge === 0 ? x + w : x;
    const originY = edge === 1 ? y + h : y;
    const dx = horizontal ? value - originX : w;
    const dy = horizontal ? h : value - originY;
    setRect(resized(originX, originY, ratio && !horizontal ? Math.abs(dy) * ratio : dx,
      ratio && horizontal ? Math.abs(dx) / ratio : dy, ratio));
  }

  const commitCrop = async () => {
    if (!file || saving) return;
    const id = ++attempt.current;
    setSaving(true);
    setFailed(false);
    let bitmap: ImageBitmap | undefined;
    try {
      bitmap = await createImageBitmap(file);
      if (attempt.current !== id) return;
      const sx = Math.round(rect.x * bitmap.width);
      const sy = Math.round(rect.y * bitmap.height);
      const sw = Math.min(bitmap.width - sx, Math.round(rect.w * bitmap.width));
      const sh = Math.min(bitmap.height - sy, Math.round(rect.h * bitmap.height));
      if (!sw || !sh) throw new Error('Empty crop');
      const canvas = document.createElement('canvas');
      canvas.width = sw;
      canvas.height = sh;
      const ctx = canvas.getContext('2d');
      if (!ctx) throw new Error('Canvas unavailable');
      ctx.drawImage(bitmap, sx, sy, sw, sh, 0, 0, sw, sh);
      const blob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, 'image/png'));
      if (!blob?.size) throw new Error('Crop encoding failed');
      if (id === attempt.current) {
        onConfirm(new File([blob], file.name.replace(/\.[^.]+$/, '') + '-crop.png', { type: 'image/png' }));
      }
    } catch {
      if (id === attempt.current) setFailed(true);
    } finally {
      bitmap?.close();
      if (id === attempt.current) setSaving(false);
    }
  };

  if (!open || !file) return null;

  return (
    <AdaptiveSheet
      open={open}
      title={t('裁剪搜索区域')}
      closeLabel={t('取消')}
      onClose={cancel}
      footer={
        <>
          {failed && <div className="crop-error" role="alert">{t('裁剪失败，请重试或选择使用原图。')}</div>}
          <button type="button" disabled={saving} className="chip" onClick={() => onConfirm(file)}>
            {t('使用原图')}
          </button>
          <button type="button" className="primary-link" disabled={saving || !dimensions.w} aria-busy={saving} onClick={() => void commitCrop()}>
            {failed ? t('重试') : t('确认裁剪')}
          </button>
        </>
      }
    >
      <p className="muted" style={{ marginTop: 0 }}>
        {t('拖动边角调整大小，拖动框内移动选区，也可在下方输入边界坐标。')}
      </p>
      <div className="action-row crop-presets">
        {(
          [
            ['free', '自由框选'],
            ['1:1', '1:1'],
            ['4:3', '4:3'],
            ['16:9', '16:9'],
          ] as const
        ).map(([key, label]) => (
          <button
            key={key}
            disabled={saving || !dimensions.w}
            aria-pressed={aspect === key}
            type="button"
            className={`chip ${aspect === key ? 'active' : ''}`}
            onClick={() => applyAspect(key)}
          >
            {key === 'free' ? t(label) : label}
          </button>
        ))}
        <button type="button" className="plain-tool" disabled={saving}
          onClick={() => { setAspect('free'); setRect({x: 0, y: 0, w: 1, h: 1}); }}>{t('重置')}</button>
      </div>
      {previewUrl ? (
        <div
          className="crop-canvas-stage"
          onPointerDown={(e) => {
            if (saving || !dimensions.w || dragStart.current || e.button !== 0) return;
            const bounds = e.currentTarget.getBoundingClientRect();
            const x = Math.max(0, Math.min(1, (e.clientX - bounds.left) / bounds.width));
            const y = Math.max(0, Math.min(1, (e.clientY - bounds.top) / bounds.height));
            e.currentTarget.setPointerCapture(e.pointerId);
            const element = e.target as HTMLElement;
            const corner = element.dataset.corner as Corner | undefined;
            const move = element.closest('.crop-selection-box') && (rect.w < 1 || rect.h < 1);
            dragStart.current = { id: e.pointerId, x, y, before: rect, mode: corner ?? (move ? 'move' : 'draw') };
          }}
          onPointerMove={(e) => {
            if (saving || dragStart.current?.id !== e.pointerId) return;
            const bounds = e.currentTarget.getBoundingClientRect();
            const cx = Math.max(0, Math.min(1, (e.clientX - bounds.left) / bounds.width));
            const cy = Math.max(0, Math.min(1, (e.clientY - bounds.top) / bounds.height));
            if (Math.hypot((cx - dragStart.current.x) * bounds.width, (cy - dragStart.current.y) * bounds.height) < 4) return;
            const {before, mode, x, y} = dragStart.current;
            if (mode === 'move') {
              setRect({...before, x: clamp(before.x + cx - x, 1 - before.w), y: clamp(before.y + cy - y, 1 - before.h)});
            } else if (mode === 'draw') {
              const next = resized(x, y, cx - x, cy - y, ratio);
              if (next.w * dimensions.w >= 1 && next.h * dimensions.h >= 1) setRect(next);
            } else {
              const west = mode.endsWith('w');
              const north = mode.startsWith('n');
              const originX = west ? before.x + before.w : before.x;
              const originY = north ? before.y + before.h : before.y;
              const dx = (west ? -1 : 1) * Math.max(1 / dimensions.w, before.w + (cx - x) * (west ? -1 : 1));
              const dy = (north ? -1 : 1) * Math.max(1 / dimensions.h, before.h + (cy - y) * (north ? -1 : 1));
              setRect(resized(originX, originY, dx, dy, ratio));
            }
          }}
          onPointerUp={e => {
            if (dragStart.current?.id === e.pointerId) dragStart.current = null;
          }}
          onLostPointerCapture={e => {
            const drag = dragStart.current;
            if (drag?.id !== e.pointerId) return;
            dragStart.current = null;
            setRect(drag.before);
          }}
          onPointerCancel={e => {
            const drag = dragStart.current;
            if (drag?.id !== e.pointerId) return;
            dragStart.current = null;
            setRect(drag.before);
          }}
        >
          <img ref={imgRef} onLoad={e => setDimensions({w: e.currentTarget.naturalWidth, h: e.currentTarget.naturalHeight})}
            src={previewUrl} alt={t('本次反搜图片预览')} />
          <div
            className="crop-selection-box"
            style={{
              left: `${rect.x * 100}%`,
              top: `${rect.y * 100}%`,
              width: `${rect.w * 100}%`,
              height: `${rect.h * 100}%`,
            }}
          >
            {['nw', 'ne', 'sw', 'se'].map(corner => <span key={corner} data-corner={corner} aria-hidden="true" />)}
          </div>
        </div>
      ) : null}
      {dimensions.w > 0 && <div className="crop-edges">
        {edges.map(([label, offset, total], index) => {
          const opposite = edges[(index + 2) % 4]![1] * total;
          return <label key={index}>{label}
            <NumberField label={label} unit="px" value={Math.round(offset * total)} disabled={saving}
              min={index < 2 ? 0 : Math.floor(opposite) + 1} max={index < 2 ? Math.ceil(opposite) - 1 : total}
              onCommit={next => adjustEdge(index, next / total)} />
          </label>;
        })}
      </div>}
    </AdaptiveSheet>
  );
}
