import { useEffect, useRef, useState, type ChangeEvent, type PointerEvent } from 'react';

/** Only pointer drags preview. Keyboard and assistive inputs commit each change. */
export function useSeekPreview(owner: unknown, commit: (value: number) => void) {
  const drag = useRef<{ id: number; value?: number } | null>(null);
  const [preview, setPreview] = useState<number | null>(null);
  const cancel = () => {
    drag.current = null;
    setPreview(null);
  };
  useEffect(() => {
    window.addEventListener('blur', cancel);
    window.addEventListener('hp:app-locked', cancel);
    document.addEventListener('visibilitychange', cancel);
    return () => {
      cancel();
      window.removeEventListener('blur', cancel);
      window.removeEventListener('hp:app-locked', cancel);
      document.removeEventListener('visibilitychange', cancel);
    };
  }, [owner]);

  return {
    preview,
    handlers: {
      onPointerDown(event: PointerEvent<HTMLInputElement>) {
        if (!event.isPrimary || event.button !== 0) return;
        event.currentTarget.setPointerCapture(event.pointerId);
        drag.current = { id: event.pointerId };
      },
      onChange(event: ChangeEvent<HTMLInputElement>) {
        const value = event.currentTarget.valueAsNumber;
        if (!drag.current) return commit(value);
        drag.current.value = value;
        setPreview(value);
      },
      onPointerUp(event: PointerEvent<HTMLInputElement>) {
        if (drag.current?.id !== event.pointerId) return;
        const { value } = drag.current;
        cancel();
        if (value !== undefined) commit(value);
      },
      onPointerCancel: cancel,
      onLostPointerCapture: cancel,
      onBlur: cancel,
    },
  };
}
