import { Worker } from 'node:worker_threads';
import type { LinkPatterns } from './link-pattern-worker.js';

let active = 0;
function failure(code: string, statusCode: number) {
  return Object.assign(new Error(code), {
    code, statusCode, publicError: true, causeCategory: 'source', retryable: statusCode !== 502,
  });
}

// One interruptible batch per request. Only pattern strings and the input cross the boundary.
export async function matchLinks(input: string, patterns: LinkPatterns[], signal?: AbortSignal) {
  if (signal?.aborted) throw failure('CANCELLED', 499);
  if (!patterns.length) return [];
  if (active >= 4) throw failure('RATE_LIMITED', 429);
  const worker = new Worker(new URL('./link-pattern-worker.js', import.meta.url), {
    workerData: { input, patterns },
    resourceLimits: { maxOldGenerationSizeMb: 32, maxYoungGenerationSizeMb: 8 },
  });
  active++;
  let cancel: (() => void) | undefined;
  let timer: NodeJS.Timeout | undefined;
  try {
    return await new Promise<string[][]>((resolve, reject) => {
      cancel = () => reject(failure('CANCELLED', 499));
      timer = setTimeout(() => reject(failure('TIMEOUT', 504)), 1000);
      signal?.addEventListener('abort', cancel, { once: true });
      worker.once('message', resolve);
      worker.once('error', () => reject(failure('PARSE', 502)));
      worker.once('exit', () => reject(failure('PARSE', 502)));
    });
  } finally {
    clearTimeout(timer);
    if (cancel) signal?.removeEventListener('abort', cancel);
    await worker.terminate().finally(() => { active--; });
  }
}
