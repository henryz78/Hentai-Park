// Older WebViews have AbortController but lack AbortSignal.any, timeout and throwIfAborted.
export function throwIfAborted(signal: AbortSignal) {
  if (signal.aborted) throw signal.reason ?? new DOMException('Aborted', 'AbortError');
}

export async function withRequestTimeout<T>(
  parent: AbortSignal, timeoutMs: number, run: (signal: AbortSignal) => Promise<T>,
): Promise<T> {
  throwIfAborted(parent);
  const controller = new AbortController();
  const cancel = () => controller.abort(parent.reason);
  const timer = setTimeout(() => controller.abort(new DOMException('Timed out', 'TimeoutError')), timeoutMs);
  parent.addEventListener('abort', cancel, {once: true});
  try {
    return await run(controller.signal);
  } finally {
    clearTimeout(timer);
    parent.removeEventListener('abort', cancel);
  }
}
