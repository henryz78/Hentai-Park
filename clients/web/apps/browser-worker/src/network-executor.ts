// 执行受限的浏览器网络请求。对照文档状态及调用时限，将未解决的验证交还给发起页面。
import dns from 'node:dns/promises';
import { createHash } from 'node:crypto';
import {
  BrowserDocumentQueue,
  validateNetworkUrl,
  hostAllowed,
  cookieDomainAllowed,
  responseChallenge,
  inspectVerificationDocument,
  type SourceBrowserExecutor,
  type SourceBrowserInput,
  type BrowserNetworkResponse,
  type NetworkResponse,
} from '@hentai-park/source-host';
import { toAbortError } from '@hentai-park/source-contract';
import {
  // 全局释放后回收无人使用的浏览器，避免进程等待空闲超时。
  closeIdleSharedBrowsers,
  // 为文档和媒体请求创建受网络策略约束的上下文。
  createGuardedContext,
  // 记录执行器持有的页面及其关闭接口。
  type GuardedPageContext,
  // 页面名额不够时让出空闲页面。
  contextSlotsWanted,
  idleReclaimers,
} from './guarded-context.js';
import { confirmPage, browserOperationError } from './confirmation.js';
import type { Page, Response } from 'playwright';
import { waitForChallenge, challengeFailure } from './challenge.js';

type RequestHandlers = {
  prepare: (request: import('@hentai-park/source-host').NetworkRequest) => Promise<Record<string, string>>;
  response: (request: { url: string; method?: string }, response: NetworkResponse) => Promise<void>;
};

const maxDocumentSessions = 8;
const maxResourceSessions = 4;
const idleSessionMs = 60_000;

type BrowserDocSession = {
  guarded: GuardedPageContext;
  handlers: RequestHandlers;
  signature: string;
  cookies: string;
  restoreCookies?: boolean;
  confirmationReady?: boolean;
  idle?: ReturnType<typeof setTimeout>;
  busy: boolean;
};

type ResourceFetchSession = {
  key: string;
  source: string;
  originHref: string;
  imageSession: boolean;
  guarded: GuardedPageContext;
  resourceUrls: Set<string>;
  inFlightHeaders: Map<string, Record<string, string>>;
  inFlightCaptured: Map<string, NetworkResponse>;
  activeCount: number;
  idle?: ReturnType<typeof setTimeout>;
  readyPromise?: Promise<void>;
};

// 不比较 secure：宿主保存时一律记为 true，比较它会让带普通 Cookie 的站点每次都重开页面。
const cookieKey = (cookies: SourceBrowserInput['cookies']) =>
  JSON.stringify(
    cookies
      .map((c) => [c.domain, c.path, c.name, c.value, Math.floor(c.expires), c.httpOnly, c.sameSite ?? 'Lax'])
      .sort((a, b) => JSON.stringify(a).localeCompare(JSON.stringify(b))),
  );

/**
 * 文档读完后页面还会保留一分钟供后续请求借用，此后只在其中 fetch 或重新导航，不再读取内容。
 * 没有显卡时站点的循环动画由 CPU 重绘，能占满一个多核，所以不再绘制它；脚本和 Cookie 照常。
 * 等三秒是让站点的后台校验脚本先跑完，换页后自动失效。
 */
const stopRendering = (page: Page) =>
  void page
    .evaluate(() => {
      setTimeout(() => {
        const sheet = new CSSStyleSheet();
        sheet.replaceSync(':root{display:none!important}');
        document.adoptedStyleSheets = [sheet];
      }, 3000);
    })
    .catch(() => {});

const failure = (code: string) =>
  Object.assign(new Error('Browser network request failed'), { code, retryable: ['NETWORK', 'TIMEOUT', 'RATE_LIMITED'].includes(code) });

function retryAfterDeadline(value: string | undefined) {
  const text = value?.trim();
  if (!text) return;
  const now = Date.now();
  const until = /^\d+$/.test(text) ? now + Number(text) * 1000 :
    text.endsWith(' GMT') ? Date.parse(text) : NaN;
  if (Number.isFinite(until) && until > now) return Math.min(until, now + 10 * 60_000);
}

/** 站点拦下了复用页面里的 fetch，需要新开页面重读。 */
const fetchRejected = new Error('document fetch rejected');

const operationError = (error: unknown, guarded?: GuardedPageContext) => {
  const code = error && typeof error === 'object' && 'code' in error ? String(error.code) : '';
  return ['CLOUDFLARE', 'VERIFICATION_REQUIRED', 'BLOCKED', 'HTTP', 'CANCELLED', 'TIMEOUT'].includes(code)
    ? browserOperationError(error)
    : (guarded?.lastError ?? browserOperationError(error));
};

export class BrowserNetworkExecutor implements SourceBrowserExecutor {
  private readonly contexts = new Map<GuardedPageContext, string>();
  private readonly pending = new Map<AbortController, string>();
  private readonly sessions = new Map<string, BrowserDocSession>();
  private readonly resourceSessions = new Map<string, ResourceFetchSession>();
  private readonly resourceInitLocks = new Map<string, Promise<ResourceFetchSession>>();
  /** 拦过页内 fetch 的站点。它们连反复使用同一页面也会触发验证，之后每次都新开页面。 */
  private readonly freshOnly = new Set<string>();
  private readonly documents = new BrowserDocumentQueue();
  private readonly readLimits = new Map<string, { source: string; until: number }>();
  private creatingSessions = 0;

  constructor(
    private readonly options: {
      executablePath?: string;
      adultConfirmed?: () => boolean;
      lookup?: typeof dns.lookup;
      transport?: (request: import('@hentai-park/source-host').NetworkRequest, domains: string[]) => Promise<NetworkResponse>;
    } = {},
  ) {}

  /** 有页面可让出时才登记：人工验证后的重读会临时新建执行器，不能一直留在全局列表里。 */
  private readonly reclaimIdle = () => {
    const page = [...this.sessions].find(([, value]) => !value.busy);
    const resource = page ? undefined : [...this.resourceSessions].find(([, value]) => value.activeCount === 0);
    if (page) void this.retire(...page).catch(() => {});
    if (resource) void this.retireResourceSession(...resource).catch(() => {});
  };

  async request(input: SourceBrowserInput): Promise<BrowserNetworkResponse> {
    const abort = new AbortController();
    const signal = AbortSignal.any([
      abort.signal,
      AbortSignal.timeout(45000),
      ...(input.request.signal ? [input.request.signal] : []),
    ]);
    this.pending.set(abort, input.source);

    try {
      if (signal.aborted) throw toAbortError(signal);
      if (input.resource) return await this.executeResource(input, signal);
      // 独立使用执行器时也要保护页面，不能让两个导航同时占用一个标签页。
      return await this.documents.run(input.source, signal, () => this.executeDocument(input, signal).catch((error) => {
        // 在被拦的页面里重试只会一直等到超时，换新页面重读一次。此时站点已记入 freshOnly，不会再走到这里。
        if (error !== fetchRejected) throw error;
        return this.executeDocument(input, signal);
      }));
    } finally {
      this.pending.delete(abort);
    }
  }

  private async retire(source: string, session: BrowserDocSession) {
    if (this.sessions.get(source) === session) this.sessions.delete(source);
    clearTimeout(session.idle);
    await session.guarded.close();
  }

  private async retireResourceSession(key: string, session: ResourceFetchSession) {
    if (this.resourceSessions.get(key) === session) this.resourceSessions.delete(key);
    clearTimeout(session.idle);
    this.contexts.delete(session.guarded);
    await session.guarded.close();
  }

  /**
   * Persistent per-source pooled browser context for `imageNetwork.mode: 'browser'` and `media.mode: 'browser'`.
   * Reuses a single warmed-up page for hundreds of concurrent image / HLS TS segment fetches (aligned with Android BrowserMedia),
   * eliminating per-image / per-segment Chromium cold launches!
   */
  private async executeResource(
    input: SourceBrowserInput,
    signal: AbortSignal,
  ): Promise<NetworkResponse & { cookies?: SourceBrowserInput['cookies'] }> {
    const { manifest, request } = input;
    const lookup = this.options.lookup ?? dns.lookup;
    const allowedResourceDomains =
      input.image || input.session === true
        ? undefined
        : [...manifest.domains, ...(manifest.media?.domains ?? []), ...(manifest.imageNetwork?.domains ?? [])];
    const target = (await validateNetworkUrl(request.url, allowedResourceDomains, lookup)).target;
    const homepage = new URL(manifest.homepage);
    const fallbackOrigin = hostAllowed(homepage.hostname, manifest.domains)
      ? homepage.href
      : 'https://' + manifest.domains[0]!.replace(/^\*\./, '') + '/';
    const originDomains = input.image ? [...manifest.domains, ...(manifest.imageNetwork?.domains ?? [])] : manifest.domains;
    const origin = (
      await validateNetworkUrl(
        request.origin ?? (input.image ? manifest.imageNetwork?.origin : manifest.media?.origin) ?? fallbackOrigin,
        originDomains,
        lookup,
      )
    ).target;

    const imageSession =
      input.image === true &&
      manifest.imageNetwork?.mode === 'browser' &&
      typeof manifest.imageNetwork.origin === 'string' &&
      new URL(manifest.imageNetwork.origin).origin === origin.origin &&
      target.origin === origin.origin &&
      hostAllowed(origin.hostname, manifest.domains);

    // 同源封面凭据更换后，旧请求可以自然结束，新请求不能借用旧账号页面。
    const partition = imageSession ? createHash('sha256').update(cookieKey(input.cookies)).digest('hex') : 'anon';
    const poolKey = JSON.stringify([input.source, origin.href, input.image === true, input.session === true, partition]);

    const getOrCreateSession = async (): Promise<ResourceFetchSession> => {
      const existing = this.resourceSessions.get(poolKey);
      if (existing && !existing.guarded.page.isClosed()) {
        clearTimeout(existing.idle);
        existing.idle = undefined;
        return existing;
      }
      if (existing) await this.retireResourceSession(poolKey, existing);
      const pendingInit = this.resourceInitLocks.get(poolKey);
      if (pendingInit) return pendingInit;

      const initPromise = (async (): Promise<ResourceFetchSession> => {
        if (this.resourceSessions.size + this.resourceInitLocks.size >= maxResourceSessions) {
          const idle = [...this.resourceSessions].find(([, value]) => value.idle && value.activeCount === 0);
          if (idle) await this.retireResourceSession(...idle);
        }
        const resourceUrls = new Set<string>();
        const inFlightHeaders = new Map<string, Record<string, string>>();
        const inFlightCaptured = new Map<string, NetworkResponse>();

        const prepareRequest = async (raw: import('@hentai-park/source-host').NetworkRequest) => {
          const headers = { ...raw.headers };
          const custom = inFlightHeaders.get(raw.url);
          if (custom) Object.assign(headers, custom);
          const same = imageSession && new URL(raw.url).origin === origin.origin;
          for (const name of Object.keys(headers)) {
            const lower = name.toLowerCase();
            if (['authorization', 'proxy-authorization'].includes(lower) || (lower === 'cookie' && !same) || (lower.startsWith('x-') && !same)) {
              delete headers[name];
            }
          }
          return headers;
        };

        const responseReceived = async (raw: { url: string; method?: string }, response: NetworkResponse) => {
          if ([301, 302, 303, 307, 308].includes(response.status) && response.headers.location) {
            const next = new URL(response.headers.location, response.url || raw.url);
            await validateNetworkUrl(next.href, allowedResourceDomains, lookup);
            resourceUrls.add(next.href);
            const prevHeaders = inFlightHeaders.get(raw.url);
            if (prevHeaders) inFlightHeaders.set(next.href, prevHeaders);
          } else if (resourceUrls.has(raw.url)) {
            inFlightCaptured.set(raw.url, response);
          }
        };

        const guarded = await createGuardedContext({
          slotSignal: signal,
          domains: manifest.domains,
          navigationDomains: originDomains,
          frameDomains: [...(manifest.frameDomains ?? []), 'challenges.cloudflare.com'],
          resourceDomains: [...(manifest.media?.domains ?? []), ...(manifest.imageNetwork?.domains ?? [])],
          resourceUrls,
          relaxStaticSubresources: true,
          cookies: imageSession ? input.cookies : [],
          executablePath: this.options.executablePath,
          lookup,
          browserNetwork: !this.options.transport,
          prepareRequest,
          response: responseReceived,
          transport: this.options.transport,
        });

        this.contexts.set(guarded, input.source);
        let docResponse: Response | undefined;
        const onRes = (res: Response) => {
          if (res.request().isNavigationRequest() && res.frame() === guarded.page.mainFrame()) docResponse = res;
        };
        guarded.page.on('response', onRes);
        const cancel = () => { void guarded.close().catch(() => {}); };
        signal.addEventListener('abort', cancel, { once: true });
        try {
          signal.throwIfAborted();
          const deadline = Date.now() + 25000;
          await guarded.page.goto(origin.href, { waitUntil: 'domcontentloaded', timeout: 25000 });
          await waitForChallenge(guarded.page, () => docResponse, signal, 'bootstrap', deadline);
          signal.throwIfAborted();
        } catch (err) {
          this.contexts.delete(guarded);
          await guarded.close();
          throw signal.aborted ? toAbortError(signal) : err;
        } finally {
          signal.removeEventListener('abort', cancel);
          guarded.page.off('response', onRes);
        }

        const created: ResourceFetchSession = {
          key: poolKey,
          source: input.source,
          originHref: origin.href,
          imageSession,
          guarded,
          resourceUrls,
          inFlightHeaders,
          inFlightCaptured,
          activeCount: 0,
        };
        this.resourceSessions.set(poolKey, created);
        idleReclaimers.add(this.reclaimIdle);
        stopRendering(guarded.page);
        return created;
      })();

      this.resourceInitLocks.set(poolKey, initPromise);
      try {
        return await initPromise;
      } finally {
        this.resourceInitLocks.delete(poolKey);
      }
    };

    const resSession = await getOrCreateSession();
    resSession.activeCount++;
    resSession.resourceUrls.add(target.href);
    if (request.headers) resSession.inFlightHeaders.set(target.href, request.headers);

    try {
      signal.throwIfAborted();
      let response: NetworkResponse | undefined;
      try {
        response = await resSession.guarded.page.evaluate(
          async (data) => {
            const result = await fetch(data.url, {
              method: data.method,
              headers: data.headers,
              credentials: data.imageSession ? 'same-origin' : 'omit',
              redirect: 'follow',
            });
            const bytes = new Uint8Array(await result.arrayBuffer());
            if (bytes.length > 32 * 1024 * 1024) throw Error('response exceeds limit');
            let body = '';
            for (let i = 0; i < bytes.length; i += 16384) {
              body += String.fromCharCode(...bytes.subarray(i, i + 16384));
            }
            return {
              status: result.status,
              headers: Object.fromEntries(result.headers.entries()),
              body: btoa(body),
              url: result.url,
            };
          },
          {
            url: target.href,
            method: request.method ?? 'GET',
            headers: request.headers,
            imageSession,
          },
        );
      } catch (error) {
        const captured = resSession.inFlightCaptured.get(target.href);
        if (
          !captured ||
          (error && typeof error === 'object' && 'code' in error && ['CLOUDFLARE', 'BLOCKED'].includes(String(error.code)))
        ) {
          throw operationError(error, resSession.guarded);
        }
        response = captured;
      }

      if (!response) throw resSession.guarded.lastError ?? failure('NETWORK');
      const remaining = responseChallenge({
        ...response,
        body: Buffer.from(response.body, 'base64').toString('utf8').slice(0, 4096),
      });
      if (remaining) {
        await this.retireResourceSession(poolKey, resSession);
        throw challengeFailure(remaining, 'completed-document');
      }
      await validateNetworkUrl(response.url, allowedResourceDomains, lookup);
      const success = response.status >= 200 && response.status < 300;
      if (!success && imageSession) await this.retireResourceSession(poolKey, resSession);
      const cookies = imageSession && success
        ? (await resSession.guarded.context.cookies([origin.href])).filter((cookie) =>
            cookieDomainAllowed(cookie.domain, manifest.domains),
          )
        : undefined;
      return {
        ...response,
        body: request.responseType === 'base64' ? response.body : Buffer.from(response.body, 'base64').toString('utf8'),
        ...(cookies ? { cookies } : {}),
      };
    } catch (error) {
      throw signal.aborted ? toAbortError(signal) : operationError(error, resSession.guarded);
    } finally {
      resSession.inFlightHeaders.delete(target.href);
      resSession.inFlightCaptured.delete(target.href);
      resSession.resourceUrls.delete(target.href);
      resSession.activeCount = Math.max(0, resSession.activeCount - 1);
      if (resSession.activeCount === 0 && this.resourceSessions.get(poolKey) === resSession) {
        if (contextSlotsWanted() || this.resourceSessions.size > maxResourceSessions || resSession.guarded.page.isClosed()) {
          await this.retireResourceSession(poolKey, resSession);
        } else {
          this.resourceSessions.delete(poolKey);
          this.resourceSessions.set(poolKey, resSession);
          resSession.idle = setTimeout(() => {
            if (resSession.activeCount === 0 && this.resourceSessions.get(poolKey) === resSession) {
              void this.retireResourceSession(poolKey, resSession).catch(() => {});
            }
          }, idleSessionMs);
          resSession.idle.unref();
        }
      }
    }
  }

  // 只运行一次原始 GET。重新导航以获取真实的业务响应，绝不直接返回人工操作后的落地页。
  async resumeVerifiedRead(input: SourceBrowserInput, guarded: GuardedPageContext, lifetime: AbortSignal) {
    const { request } = input;
    if (input.resource || (request.method ?? 'GET').toUpperCase() !== 'GET' ||
        request.body != null || request.bodyBase64 != null || request.connectAddress || !guarded.resumeRead) {
      throw failure('BLOCKED');
    }
    const signal = AbortSignal.any([lifetime, AbortSignal.timeout(45000), ...(request.signal ? [request.signal] : [])]);
    signal.throwIfAborted();
    return this.executeDocument(input, signal, guarded);
  }

  private async executeDocument(
    input: SourceBrowserInput,
    signal: AbortSignal,
    verified?: GuardedPageContext,
  ): Promise<BrowserNetworkResponse> {
    const { manifest, request } = input;
    const lookup = this.options.lookup ?? dns.lookup;
    const target = (await validateNetworkUrl(request.url, manifest.domains, lookup)).target;
    const read = !verified && ['GET', 'HEAD'].includes((request.method ?? 'GET').toUpperCase()) &&
      request.body == null && request.bodyBase64 == null;
    const limitKey = JSON.stringify([input.source, target.origin]);
    if (read) {
      const limit = this.readLimits.get(limitKey);
      if (limit && limit.until > Date.now()) throw failure('RATE_LIMITED');
      if (limit) this.readLimits.delete(limitKey);
    }
    const homepage = new URL(manifest.homepage);
    const fallbackOrigin = hostAllowed(homepage.hostname, manifest.domains)
      ? homepage.href
      : 'https://' + manifest.domains[0]!.replace(/^\*\./, '') + '/';
    const origin = (
      await validateNetworkUrl(request.origin ?? manifest.network?.origin ?? fallbackOrigin, manifest.domains, lookup)
    ).target;

    const confirmation = manifest.network?.confirmation;
    const documentRequest =
      target.origin === origin.origin &&
      (request.method ?? 'GET').toUpperCase() === 'GET' &&
      request.body === undefined &&
      request.bodyBase64 === undefined &&
      request.responseType !== 'base64' &&
      Object.entries(request.headers ?? {}).every(
        ([name, value]) =>
          ['user-agent', 'cookie', 'referer', 'accept-encoding'].includes(name.toLowerCase()) ||
          (name.toLowerCase() === 'accept' && value.toLowerCase().includes('text/html')),
      );

    if (request.followRedirects === false) throw failure('CONFIG');
    if (request.bodyBase64 !== undefined || (request.body !== undefined && Buffer.byteLength(request.body) > 2 * 1024 * 1024)) {
      throw failure('CONFIG');
    }

    let guarded = verified;
    let fetching = false;
    let applied = false;
    let expected = target.href;
    let expectedMethod = (request.method ?? 'GET').toUpperCase();
    let session: BrowserDocSession | undefined;
    let succeeded = false;
    let reserved = false;
    let onResponse: ((response: Response) => void) | undefined;

    const cancel = () => {
      if (session) void this.retire(input.source, session).catch(() => {});
      else void guarded?.close().catch(() => {});
    };

    try {
      const prepareRequest = async (raw: import('@hentai-park/source-host').NetworkRequest) => {
        const active = (fetching || documentRequest) && raw.url === expected && (raw.method ?? 'GET') === expectedMethod;
        const headers = { ...raw.headers };
        if (active && !applied) {
          Object.assign(headers, request.headers ?? {});
          applied = true;
        }
        return headers;
      };
      const responseReceived = async (raw: { url: string; method?: string }, response: NetworkResponse) => {
        if ((fetching || documentRequest) && raw.url === expected && (raw.method ?? 'GET') === expectedMethod) {
          if ([301, 302, 303, 307, 308].includes(response.status) && response.headers.location) {
            const next = new URL(response.headers.location, response.url || raw.url);
            await validateNetworkUrl(next.href, manifest.domains, lookup);
            expected = next.href;
            if ((response.status === 303 && expectedMethod !== 'HEAD') || ([301, 302].includes(response.status) && expectedMethod === 'POST')) {
              expectedMethod = 'GET';
            }
          }
        }
      };

      const signature = JSON.stringify([manifest, origin.href]);
      const handlers: RequestHandlers = { prepare: prepareRequest, response: responseReceived };
      let reuseDocument = false;
      let confirmedOrigin = false;

      if (verified) {
        verified.resumeRead!([...(manifest.frameDomains ?? []), 'challenges.cloudflare.com'], {
          prepareRequest, response: responseReceived,
        });
      }
      session = verified ? undefined : this.sessions.get(input.source);
      if (session && ((documentRequest && this.freshOnly.has(input.source)) || session.signature !== signature || session.cookies !== cookieKey(input.cookies) || session.guarded.page.isClosed())) {
        await this.retire(input.source, session);
        session = undefined;
      }
      if (session) {
        clearTimeout(session.idle);
        session.busy = true;
        session.handlers.prepare = prepareRequest;
        session.handlers.response = responseReceived;
        guarded = session.guarded;
        guarded.resetError();
        if (session.restoreCookies) {
          // 宿主可能收紧 Secure 属性或合并同名条目。先停止旧文档，再用已确认的快照替换。
          signal.throwIfAborted();
          await guarded.page.goto('about:blank', { waitUntil: 'commit', timeout: 2000 });
          await guarded.context.clearCookies();
          if (input.cookies.length) await guarded.context.addCookies(input.cookies);
          session.restoreCookies = false;
        } else {
          // 需要确认的站点仍读取渲染后的网页：catalog-fc2 的标题由页面脚本翻译，直接 fetch 会得到另一种语言。
          reuseDocument = !(confirmation && documentRequest) && new URL(guarded.page.url()).origin === origin.origin;
        }
      } else if (!verified && this.sessions.size + this.creatingSessions >= maxDocumentSessions) {
        const idle = [...this.sessions].find(([, value]) => !value.busy);
        if (idle) await this.retire(...idle);
      }
      if (!verified && !session) {
        this.creatingSessions++;
        reserved = true;
      }

      if (!guarded) {
        guarded = await createGuardedContext({
          slotSignal: signal,
          domains: manifest.domains,
          navigationDomains: manifest.domains,
          frameDomains: [...(manifest.frameDomains ?? []), 'challenges.cloudflare.com'],
          relaxStaticSubresources: true,
          cookies: input.cookies,
          executablePath: this.options.executablePath,
          lookup,
          browserNetwork: !this.options.transport,
          prepareRequest: (raw) => handlers.prepare(raw),
          response: (raw, res) => handlers.response(raw, res),
          transport: this.options.transport,
        });
      }
      if (!verified && !session) {
        session = { guarded, handlers, signature, cookies: cookieKey(input.cookies), busy: true };
        this.sessions.set(input.source, session);
        idleReclaimers.add(this.reclaimIdle);
      }
      if (reserved) {
        this.creatingSessions--;
        reserved = false;
      }
      signal.addEventListener('abort', cancel, { once: true });
      signal.throwIfAborted();
      this.contexts.set(guarded, input.source);

      let documentResponse: Response | undefined;
      onResponse = (response) => {
        if (response.request().isNavigationRequest() && response.frame() === guarded!.page.mainFrame()) {
          documentResponse = response;
        }
      };
      guarded.page.on('response', onResponse);

      // 上次同源文档已完成确认且目标仍携带全部必要 Cookie 时，不重复加载首页。
      // 目标页自身仍须通过验证、确认层、正文和必要 Cookie 检查。
      let confirmedSession = false;
      const requiredCookies = confirmation?.requiredCookies;
      if (documentRequest && session?.confirmationReady && requiredCookies?.length) {
        const active = await guarded.context.cookies([target.href]);
        confirmedSession = requiredCookies.every(name => active.some(cookie => cookie.name === name && cookie.value));
      }
      // 必要 Cookie 都在，说明确认已经通过。目标页没有就绪标记时不必一直等到超时。
      confirmedOrigin = confirmedSession;
      const bootstrap = documentRequest && (!confirmation || verified || confirmedSession) ? target : origin;
      let documentContext = !reuseDocument && documentRequest && target.href === bootstrap.href;
      fetching = documentContext;
      const deadline = Date.now() + 30000;
      if (!reuseDocument) {
        await guarded.page.goto(bootstrap.href, {
          waitUntil: 'domcontentloaded',
          timeout: Math.max(1, deadline - Date.now()),
        });
        await waitForChallenge(guarded.page, () => documentResponse, signal, 'bootstrap', deadline, request.challengeDeadlineAt, request.reportStage, confirmation?.readySelector);
      }

      let confirmationReady = false;
      const confirmDocument = async () => {
        if (confirmation) {
          let observedUntil: number | undefined;
          let gateSeen = false;
          let acted = false;
          let stable: { url: string; documentId: number; since: number } | undefined;
          const required = confirmation.requiredCookies ?? [];
          for (;;) {
            signal.throwIfAborted();
            await waitForChallenge(guarded!.page, () => documentResponse, signal, 'confirmation', deadline, request.challengeDeadlineAt, request.reportStage, confirmation?.readySelector);
            const state = await confirmPage(guarded!.page, confirmation, origin.href,
              !acted && (!confirmation.auto?.birthDate || this.options.adultConfirmed?.() === true),
              Math.max(1, deadline - Date.now()));
            if (!state.valid) throw failure('VERIFICATION_REQUIRED');
            if (state.gate) observedUntil ??= Date.now() + 4000;
            if (state.gate) request.reportStage?.('confirmation');
            gateSeen = gateSeen || state.gate;
            // 与挑战页相同，仅在确实能看到确认层时提前回传给业务调用。
            if (state.gate && request.challengeDeadlineAt && Date.now() >= request.challengeDeadlineAt - 1000) {
              throw failure('VERIFICATION_REQUIRED');
            }
            // 页面与 Cookie 可能先后就绪。同址刷新也要重新计时，不重复执行确认操作。
            if (state.gate || !state.ready) stable = undefined;
            if (state.acted) acted = state.navigated ? false : true;
            if (!state.gate && state.ready && (gateSeen || required.length)) {
              const url = guarded!.page.url();
              const cookies = await guarded!.context.cookies([url]);
              const now = Date.now();
              signal.throwIfAborted();
              if (now >= Math.min(deadline, request.challengeDeadlineAt ?? deadline)) throw failure('VERIFICATION_REQUIRED');
              if (url !== guarded!.page.url() ||
                  required.some((name) => !cookies.some((cookie) => cookie.name === name && cookie.value))) {
                stable = undefined;
              } else if (stable?.url !== url || stable.documentId !== state.documentId) {
                stable = { url, documentId: state.documentId!, since: now };
              }
              if (!stable || now - stable.since < 500) {
                await new Promise((resolve) => setTimeout(resolve, 100));
                continue;
              }
            }
            if (!state.gate) {
              if (gateSeen && state.ready) request.reportStage?.('resuming');
              if (documentContext) {
                const html = await guarded!.page.evaluate(() => document.contentType === 'text/html');
                if (state.ready || confirmedOrigin || !html || (documentResponse?.status() ?? 200) >= 400) {
                  confirmationReady = state.ready && html && required.length > 0;
                  break;
                }
              } else if (state.ready || !gateSeen) {
                if (!documentRequest) break;
                if (state.ready) {
                  const cookies = await guarded!.context.cookies([guarded!.page.url()]);
                  confirmedOrigin = (confirmation.requiredCookies ?? []).every((name) =>
                    cookies.some((cookie) => cookie.name === name && cookie.value),
                  );
                }
                documentContext = true;
                fetching = true;
                observedUntil = undefined;
                gateSeen = false;
                acted = false;
                if (guarded!.page.url() !== target.href) {
                  await guarded!.page.goto(target.href, {
                    waitUntil: 'domcontentloaded',
                    timeout: Math.max(1, deadline - Date.now()),
                  });
                }
                await waitForChallenge(guarded!.page, () => documentResponse, signal, 'target-document', deadline, request.challengeDeadlineAt, request.reportStage, confirmation.readySelector);
                continue;
              }
            }
            if (Date.now() >= Math.min(deadline, observedUntil ?? deadline)) throw failure('VERIFICATION_REQUIRED');
            await new Promise((resolve) => setTimeout(resolve, 100));
          }
          if (documentContext || gateSeen) {
            const cookies = await guarded!.context.cookies([guarded!.page.url()]);
            if ((confirmation.requiredCookies ?? []).some((name) => !cookies.some((cookie) => cookie.name === name && cookie.value))) {
              throw failure('VERIFICATION_REQUIRED');
            }
          }
        }
      };

      if (documentRequest && !confirmation && !reuseDocument) {
        documentContext = true;
        fetching = true;
        if (guarded.page.url() !== target.href) {
          await guarded.page.goto(target.href, {
            waitUntil: 'domcontentloaded',
            timeout: Math.max(1, deadline - Date.now()),
          });
        }
        await waitForChallenge(guarded.page, () => documentResponse, signal, 'target-document', deadline, request.challengeDeadlineAt, request.reportStage);
      }
      if (!reuseDocument) await confirmDocument();

      const readDocument = async (): Promise<NetworkResponse & { embedded?: boolean }> => {
        if (!documentResponse) throw guarded!.lastError ?? failure('NETWORK');
        const navigation = documentResponse;
        const current = await guarded!.page.evaluate(inspectVerificationDocument, { readySelector: confirmation?.readySelector });
        if (navigation !== documentResponse || current.url !== navigation.url()) throw guarded!.lastError ?? failure('NETWORK');
        const headers = await documentResponse.allHeaders();
        delete headers['content-length'];
        delete headers['content-encoding'];
        const body = current.type === 'text/html' ? Buffer.from(current.html) : await navigation.body();
        if (body.length > 32 * 1024 * 1024) throw failure('PARSE');
        return { status: navigation.status(), headers, body: body.toString('base64'), url: current.url, embedded: current.embedded };
      };

      let response: NetworkResponse | undefined;
      if (documentContext) {
        response = await readDocument();
      } else {
        fetching = true;
        const fetchTarget = () =>
          guarded!.page.evaluate(
            async (data) => {
              const result = await fetch(data.url, {
                method: data.method,
                headers: data.headers,
                body: data.body,
                credentials: 'include',
                redirect: 'follow',
              });
              const bytes = new Uint8Array(await result.arrayBuffer());
              if (bytes.length > 32 * 1024 * 1024) throw Error('response exceeds limit');
              let body = '';
              for (let i = 0; i < bytes.length; i += 16384) {
                body += String.fromCharCode(...bytes.subarray(i, i + 16384));
              }
              let gate = false;
              let hiddenGate = false;
              if (data.confirmationSelector && /^text\/html\b/i.test(result.headers.get('content-type') ?? '')) {
                const doc = new DOMParser().parseFromString(new TextDecoder().decode(bytes), 'text/html');
                const gates = Array.from(doc.querySelectorAll<HTMLElement>(data.confirmationSelector));
                hiddenGate = gates.length > 0 && Boolean(data.readySelector && doc.querySelector(data.readySelector)) &&
                  gates.every((el) => el.closest('[hidden]') || el.style.display === 'none');
                gate = gates.length > 0 && !hiddenGate;
              }
              return {
                status: result.status,
                headers: Object.fromEntries(result.headers.entries()),
                body: btoa(body),
                url: result.url,
                gate,
                hiddenGate,
              };
            },
            {
              url: target.href,
              method: request.method ?? 'GET',
              headers: request.headers,
              body: request.body,
              confirmationSelector: confirmation?.selector,
              readySelector: confirmation?.readySelector,
            },
          );
        response = await fetchTarget();
        const classify = () => responseChallenge({ ...response!, readySelector: confirmation?.readySelector, body: Buffer.from(response!.body, 'base64').toString('utf8') });
        const challenge = classify();
        const gate = (response as NetworkResponse & { gate?: boolean }).gate;
        if (challenge || gate) {
          const method = (request.method ?? 'GET').toUpperCase();
          const safe =
            request.bodyBase64 === undefined &&
            ((['GET', 'HEAD'].includes(method) && request.body === undefined) ||
              (method === 'POST' && request.readOnly === true && typeof request.body === 'string' && Buffer.byteLength(request.body) <= 2 * 1024 * 1024));
          if (challenge && documentRequest) {
            this.freshOnly.add(input.source);
            if (reuseDocument) throw fetchRejected;
          }
          if (challenge === 'BLOCKED' || !safe) throw challengeFailure(challenge ?? 'VERIFICATION_REQUIRED', 'target-response');
          request.reportStage?.(challenge ? 'challenge' : 'confirmation');
          await guarded.page.goto(target.href, {
            waitUntil: 'domcontentloaded',
            timeout: Math.max(1, deadline - Date.now()),
          });
          await waitForChallenge(guarded.page, () => documentResponse, signal, 'target-recovery', deadline, request.challengeDeadlineAt, request.reportStage, confirmation?.readySelector);
          documentContext = true;
          await confirmDocument();
          if (signal.aborted) throw toAbortError(signal);
          request.reportStage?.('resuming');
          response = documentRequest ? await readDocument() : await fetchTarget();
          const repeated = classify();
          if (repeated) throw challengeFailure(repeated, 'target-replay');
        }
        if ((response as NetworkResponse & { gate?: boolean }).gate) throw failure('VERIFICATION_REQUIRED');
        if ((response as NetworkResponse & { hiddenGate?: boolean }).hiddenGate && confirmation?.requiredCookies?.length) {
          const active = await guarded.context.cookies([response.url]);
          if (confirmation.requiredCookies.some((name) => !active.some((cookie) => cookie.name === name && cookie.value))) {
            throw failure('VERIFICATION_REQUIRED');
          }
        }
      }

      if (!response) throw guarded.lastError ?? failure('NETWORK');
      const remaining = responseChallenge({ ...response, readySelector: confirmation?.readySelector, body: Buffer.from(response.body, 'base64').toString('utf8') });
      if (remaining) throw challengeFailure(remaining, 'completed-document');
      const final = await validateNetworkUrl(response.url, manifest.domains, lookup);
      // 首次限流仍将原响应交给插件。后续同站同源读取遵守服务器给出的时间，不自动重放。
      if (read && response.status === 429 && final.target.origin === target.origin && !signal.aborted) {
        const until = retryAfterDeadline(response.headers['retry-after']);
        if (until) {
          if (this.readLimits.size >= 64) this.readLimits.delete(this.readLimits.keys().next().value!);
          this.readLimits.set(limitKey, { source: input.source, until });
        }
      }
      const cookies = response.status >= 200 && response.status < 300
        ? (await guarded.context.cookies()).filter((cookie) =>
            cookieDomainAllowed(cookie.domain, manifest.domains),
          )
        : undefined;
      let cookiesCommitted: BrowserNetworkResponse['cookiesCommitted'];
      if (session && cookies) {
        const completed = session;
        // 页内 fetch 不换页面，沿用原来的确认结果。
        if (!reuseDocument) completed.confirmationReady = documentContext && confirmationReady && final.target.origin === origin.origin;
        const observed = cookieKey(cookies);
        completed.cookies = observed;
        cookiesCommitted = snapshot => {
          if (completed.busy || this.sessions.get(input.source) !== completed || completed.cookies !== observed) return;
          completed.cookies = cookieKey(snapshot);
          completed.restoreCookies = completed.cookies !== observed;
        };
      }
      succeeded = !!cookies;
      return {
        ...response,
        body: request.responseType === 'base64' ? response.body : Buffer.from(response.body, 'base64').toString('utf8'),
        cookies,
        cookiesCommitted,
      };
    } catch (error) {
      if (error === fetchRejected && !signal.aborted) throw error;
      throw signal.aborted ? toAbortError(signal) : operationError(error, guarded);
    } finally {
      if (reserved) this.creatingSessions--;
      signal.removeEventListener('abort', cancel);
      if (guarded) {
        if (onResponse) guarded.page.off('response', onResponse);
        this.contexts.delete(guarded);
        if (session && succeeded && !signal.aborted && !contextSlotsWanted() && !guarded.page.isClosed() &&
            this.sessions.get(input.source) === session && this.sessions.size <= maxDocumentSessions) {
          session.busy = false;
          stopRendering(guarded.page);
          // 成功归还时移到末尾。容量不足时先释放最久未用的空闲页。
          this.sessions.delete(input.source);
          this.sessions.set(input.source, session);
          const returned = session;
          session.idle = setTimeout(() => {
            if (!returned.busy && this.sessions.get(input.source) === returned) {
              void this.retire(input.source, returned).catch(() => {});
            }
          }, idleSessionMs);
          session.idle.unref();
        } else if (session) {
          await this.retire(input.source, session);
        } else {
          await guarded.close();
        }
      }
    }
  }

  async dispose(source?: string) {
    for (const [key, limit] of this.readLimits) {
      if (source === undefined || limit.source === source) this.readLimits.delete(key);
    }
    for (const [controller, owner] of this.pending) {
      if (source === undefined || owner === source) controller.abort();
    }
    await Promise.all(
      [...this.sessions]
        .filter(([owner]) => source === undefined || owner === source)
        .map(([owner, session]) => this.retire(owner, session)),
    );
    await Promise.all(
      [...this.resourceSessions]
        .filter(([, session]) => source === undefined || session.source === source)
        .map(([key, session]) => this.retireResourceSession(key, session)),
    );
    await Promise.all(
      [...this.contexts]
        .filter(([, owner]) => source === undefined || owner === source)
        .map(async ([context]) => {
          this.contexts.delete(context);
          await context.close();
        }),
    );
    if (source === undefined) await closeIdleSharedBrowsers();
  }
}
