export interface CachedImage {
  bytes: Buffer;
  mime: string;
  etag: string;
}

interface Request {
  owner: AbortSignal;
  controller: AbortController;
  readers: Set<(result: CachedImage | undefined, error?: unknown) => void>;
}

// A token owns the upstream operation, while individual HTTP requests own their wait.
// Losing the token invalidates that operation only. Other valid tokens can start a new one.
export class ImageRequests {
  private readonly active = new Map<string, Request>();

  async read(
    key: string,
    grant: AbortSignal,
    signal: AbortSignal | undefined,
    load: (signal: AbortSignal) => Promise<CachedImage>,
  ): Promise<CachedImage> {
    for (;;) {
      signal?.throwIfAborted();
      grant.throwIfAborted();
      let request = this.active.get(key);
      if (!request || request.owner.aborted) {
        request = this.start(key, grant, load);
      }
      try {
        return await this.wait(key, request, signal);
      } catch (error) {
        if (!request.owner.aborted || grant.aborted || signal?.aborted) throw error;
      }
    }
  }

  private start(key: string, owner: AbortSignal, load: (signal: AbortSignal) => Promise<CachedImage>) {
    const request: Request = {owner, controller: new AbortController(), readers: new Set()};
    this.active.set(key, request);
    const upstream = AbortSignal.any([owner, request.controller.signal]);
    const finish = (result?: CachedImage, error?: unknown) => {
      if (this.active.get(key) === request) this.active.delete(key);
      for (const reader of request.readers) reader(result, error);
    };
    void Promise.resolve().then(() => load(upstream)).then(
      image => finish(image),
      error => finish(undefined, error),
    );
    return request;
  }

  private wait(key: string, request: Request, signal?: AbortSignal) {
    return new Promise<CachedImage>((resolve, reject) => {
      const done = (result?: CachedImage, error?: unknown) => {
        request.readers.delete(done);
        signal?.removeEventListener('abort', cancel);
        if (result && !request.owner.aborted) resolve(result);
        else reject(request.owner.reason ?? error);
      };
      const cancel = () => {
        done(undefined, signal?.reason);
        if (!request.readers.size) {
          if (this.active.get(key) === request) this.active.delete(key);
          request.controller.abort();
        }
      };
      request.readers.add(done);
      signal?.addEventListener('abort', cancel, {once: true});
      if (signal?.aborted) cancel();
    });
  }
}
