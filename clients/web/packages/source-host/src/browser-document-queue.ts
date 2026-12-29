import { toAbortError } from '@hentai-park/source-contract';
import { HostError } from './network-primitives.js';

type Waiter = { start: () => void };

/** 每个站点只交给一个调用使用页面。等待者取消时立即退队，不阻塞后续调用。 */
export class BrowserDocumentQueue {
  private readonly waiting = new Map<string, Waiter[]>();

  async run<T>(source: string, signal: AbortSignal | undefined, action: () => Promise<T>): Promise<T> {
    if (signal?.aborted) throw toAbortError(signal);
    const queue = this.waiting.get(source) ?? [];
    if (this.waiting.has(source)) {
      if (queue.length >= 64) throw new HostError('RATE_LIMITED', 'browser queue full');
      await new Promise<void>((resolve, reject) => {
        const waiter = {
          start: () => {
            signal?.removeEventListener('abort', cancel);
            resolve();
          },
        };
        const cancel = () => {
          const index = queue.indexOf(waiter);
          if (index >= 0) queue.splice(index, 1);
          reject(toAbortError(signal!));
        };
        queue.push(waiter);
        signal?.addEventListener('abort', cancel, { once: true });
      });
    } else {
      this.waiting.set(source, queue);
    }
    try {
      if (signal?.aborted) throw toAbortError(signal);
      return await action();
    } finally {
      const next = queue.shift();
      if (next) next.start();
      else this.waiting.delete(source);
    }
  }
}
