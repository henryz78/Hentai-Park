import type { Browser, BrowserContext, BrowserType, Page } from 'playwright';
import dns from 'node:dns/promises';
import { isAbsolute } from 'node:path';
import {
  NetworkBroker,
  validateNetworkUrl,
  redirectRequest,
  hostAllowed,
  cookieDomainAllowed,
  backgroundRead,
  type NetworkRequest,
  type NetworkResponse,
} from '@hentai-park/source-host';
import { toPluginError, toAbortError, type PluginManifest, type PluginError } from '@hentai-park/source-contract';
import { interceptRequests } from './interception.js';
import type { BrowserCookie } from './index.js';
import { createBrowserTunnel, type WebSocketPolicy } from './browser-tunnel.js';
import { getSourceUserAgent } from './user-agent.js';

export interface GuardedContextOptions {
  domains: string[];
  browserNetwork?: boolean;
  prepareRequest?: (request: NetworkRequest) => Promise<Record<string, string>>;
  response?: (request: { url: string; method: string }, response: NetworkResponse) => Promise<void>;
  navigationDomains?: string[];
  frameDomains?: string[];
  resourceDomains?: string[];
  maxResourceBytes?: number;
  resourceUrls?: Set<string>;
  captureResponseUrls?: ReadonlySet<string>;
  cookies?: BrowserCookie[];
  storageState?: Awaited<ReturnType<BrowserContext['storageState']>>;
  /** Server-derived per-game profile path; never accepted from a client request. */
  userDataDirectory?: string;
  executablePath?: string;
  signal?: AbortSignal;
  /** 仅取消容量等待。复用池里的上下文不应被第一次请求的超时关闭。 */
  slotSignal?: AbortSignal;
  allowPopups?: boolean;
  allowDeclaredWebSockets?: boolean;
  relaxStaticSubresources?: boolean;
  lookup?: typeof dns.lookup;
  transport?: (request: NetworkRequest, domains: string[]) => Promise<NetworkResponse>;
}

export interface GuardedPageContext {
  context: BrowserContext;
  page: Page;
  readonly activePage: Page;
  readonly lastError?: PluginError;
  resetError(): void;
  // 人工验证交回原读取时，收窄到普通读取可用的子框架与网络处理器。
  resumeRead?(frames: string[], hooks: Pick<GuardedContextOptions, 'prepareRequest' | 'response'>): void;
  close(): Promise<void>;
}

const failure = (code: string) =>
  Object.assign(new Error('Controlled browser operation failed'), {
    code,
    retryable: ['NETWORK', 'TIMEOUT', 'RATE_LIMITED'].includes(code),
  });

/** 读取资源相关的环境变量：非数字或越界时回到默认值。 */
function envNumber(name: string, fallback: number, min: number, max: number): number {
  const value = Number(process.env[name]);
  return Number.isFinite(value) && value >= min && value <= max ? Math.floor(value) : fallback;
}

const MAX_ACTIVE_CONTEXTS = envNumber('PARK_BROWSER_MAX_PAGES', 16, 4, 64);
const BROWSER_IDLE_MS = envNumber('PARK_BROWSER_IDLE_SECONDS', 120, 10, 3600) * 1000;
let activeContexts = 0;
const contextWaiters: Array<{ wake: () => void; cancel: () => void }> = [];
/** 名额用满时，请持有空闲页面的一方立即关掉一个，不让新请求等保留时间到期。 */
export const idleReclaimers = new Set<() => void>();
export const contextSlotsWanted = () => contextWaiters.length > 0;

async function acquireContextSlot(signal?: AbortSignal): Promise<void> {
  signal?.throwIfAborted();
  if (activeContexts < MAX_ACTIVE_CONTEXTS) {
    activeContexts++;
    return;
  }
  if (contextWaiters.length >= 64) throw failure('RATE_LIMITED');
  await new Promise<void>((resolve, reject) => {
    const waiter = {
      wake: () => {
        signal?.removeEventListener('abort', waiter.cancel);
        resolve();
      },
      cancel: () => {
        const idx = contextWaiters.indexOf(waiter);
        if (idx >= 0) contextWaiters.splice(idx, 1);
        reject(toAbortError(signal!));
      },
    };
    contextWaiters.push(waiter);
    for (const reclaim of idleReclaimers) reclaim();
    signal?.addEventListener('abort', waiter.cancel, { once: true });
  });
}

function releaseContextSlot() {
  const next = contextWaiters.shift();
  if (next) {
    next.wake();
  } else {
    activeContexts = Math.max(0, activeContexts - 1);
  }
}

interface SharedBrowserEntry {
  browser: Browser;
  tunnel: Awaited<ReturnType<typeof createBrowserTunnel>>;
  refs: number;
  idleTimer?: ReturnType<typeof setTimeout>;
  launching?: Promise<void>;
}

/**
 * 解析 Chromium 可执行文件。未显式指定时 Playwright 会为 `headless: true` 改用精简的 chromium_headless_shell：
 * 它的 `sec-ch-ua` 请求头带 HeadlessChrome 品牌，不发 Accept-Language，`navigator.plugins` 为空，
 * 在 Cloudflare 验证中被拒绝的概率明显更高。始终回落到完整 Chromium（新 headless），与 playwrightFactory 一致。
 */
async function resolveChromiumExecutable(executablePath?: string): Promise<string> {
  return executablePath || process.env.PLAYWRIGHT_EXECUTABLE_PATH || (await loadChromium()).executablePath();
}

/** Playwright 加载后常驻约 70 MB，所以到第一次真要启动 Chromium 时才加载。 */
let chromiumLoading: Promise<BrowserType> | undefined;
function loadChromium(): Promise<BrowserType> {
  chromiumLoading ??= import('playwright').then((module) => module.chromium, (error) => { chromiumLoading = undefined; throw error; });
  return chromiumLoading;
}

const sharedBrowsers = new Map<string, SharedBrowserEntry>();
let sharedMutation: Promise<unknown> = Promise.resolve();

function withSharedLock<T>(fn: () => Promise<T>): Promise<T> {
  const p = sharedMutation.then(fn);
  sharedMutation = p.then(
    () => undefined,
    () => undefined,
  );
  return p;
}

const STEALTH_INIT_SCRIPT = `(() => {
  try {
    Object.defineProperty(navigator, 'webdriver', { get: () => false, configurable: true });
    if (navigator.userAgentData && Array.isArray(navigator.userAgentData.brands)) {
      const cleanBrands = navigator.userAgentData.brands.map(b => ({
        brand: String(b.brand || '').replace(/HeadlessChrome/gi, 'Google Chrome'),
        version: b.version
      }));
      Object.defineProperty(navigator.userAgentData, 'brands', { get: () => cleanBrands });
    }
    if (!window.chrome) {
      Object.defineProperty(window, 'chrome', { value: { runtime: {} }, configurable: true });
    }
  } catch {}
})();`;

// 完整 Chromium 会给每个窗口的地址栏下拉框另起一个渲染进程（约 25 MB），无界面时用不到。
// 重复的 --disable-features 只有最后一个生效，所以要带上 Playwright 1.65 的默认清单，升级时对照。
const DISABLED_FEATURES = [
  'AvoidUnnecessaryBeforeUnloadCheckSync', 'DestroyProfileOnBrowserClose', 'HttpsUpgrades', 'HttpsFirstBalancedModeAutoEnable',
  'LensOverlay', 'MediaRouter', 'PaintHolding', 'ThirdPartyStoragePartitioning', 'AvoidCorsURLLoaderRestartOnRedirect',
  'TcpPortRandomizationWin', 'OptimizationHints', 'NetworkTimeServiceQuerying', 'AimEnabled', 'PreconnectToSearch',
  'WebUIOmniboxPopup',
];

const CHROMIUM_STEALTH_ARGS = [
  '--disable-features=' + DISABLED_FEATURES.join(','),
  '--autoplay-policy=no-user-gesture-required',
  '--disable-blink-features=AutomationControlled',
  '--disable-quic',
  '--force-webrtc-ip-handling-policy=disable_non_proxied_udp',
];

// 在共享锁内复核实例和租约，避免已排队的空闲回收误关后来复用或替换的浏览器。
async function closeIdleBrowser(key: string, entry: SharedBrowserEntry) {
  if (sharedBrowsers.get(key) !== entry || entry.refs !== 0) return;
  clearTimeout(entry.idleTimer);
  sharedBrowsers.delete(key);
  try {
    await entry.browser.close();
  } finally {
    await entry.tunnel.close();
  }
}

// 服务关闭时直接等待空闲浏览器和代理退出，其他执行器仍在使用的租约不受影响。
export function closeIdleSharedBrowsers() {
  return withSharedLock(async () => {
    await Promise.all(Array.from(sharedBrowsers, ([key, entry]) => closeIdleBrowser(key, entry)));
  });
}

// WebSocket 白名单绑定在浏览器进程的隧道上，只有白名单相同的上下文共享浏览器。
async function acquireSharedBrowser(executablePath?: string, webSocket?: WebSocketPolicy): Promise<{
  browser: Browser;
  tunnel: Awaited<ReturnType<typeof createBrowserTunnel>>;
  release: () => Promise<void>;
}> {
  const key = (executablePath ?? process.env.PLAYWRIGHT_EXECUTABLE_PATH ?? 'default') +
    (webSocket ? '\0' + [...webSocket.domains].sort().join(',') : '');
  return withSharedLock(async () => {
    let entry = sharedBrowsers.get(key);
    if (entry && !entry.browser.isConnected()) {
      clearTimeout(entry.idleTimer);
      await entry.tunnel.close().catch(() => {});
      sharedBrowsers.delete(key);
      entry = undefined;
    }
    if (!entry) {
      // 首页后台读取不负责启动浏览器，交给用户手动重试。
      if (backgroundRead.getStore()) {
        throw Object.assign(failure('VERIFICATION_REQUIRED'), { details: { reason: 'BROWSER_IDLE' } });
      }
      const tunnel = await createBrowserTunnel(webSocket);
      try {
        const browser = await (await loadChromium()).launch({
          headless: true,
          executablePath: await resolveChromiumExecutable(executablePath),
          ...tunnel.launchOptions(CHROMIUM_STEALTH_ARGS),
        });
        entry = { browser, tunnel, refs: 0 };
        browser.on('disconnected', () => {
          if (sharedBrowsers.get(key) === entry) {
            clearTimeout(entry?.idleTimer);
            void tunnel.close().catch(() => {});
            sharedBrowsers.delete(key);
          }
        });
        sharedBrowsers.set(key, entry);
      } catch (err) {
        await tunnel.close().catch(() => {});
        throw err;
      }
    }
    clearTimeout(entry.idleTimer);
    entry.idleTimer = undefined;
    entry.refs++;
    let released = false;
    return {
      browser: entry.browser,
      tunnel: entry.tunnel,
      release: async () => {
        if (released) return;
        released = true;
        await withSharedLock(async () => {
          const current = sharedBrowsers.get(key);
          if (!current || current !== entry) return;
          current.refs = Math.max(0, current.refs - 1);
          if (current.refs === 0) {
            current.idleTimer = setTimeout(() => {
              void withSharedLock(() => closeIdleBrowser(key, current)).catch(() => {});
            }, BROWSER_IDLE_MS);
            current.idleTimer.unref();
          }
        });
      },
    };
  });
}

/** A browser context with no network path outside the shared checked HTTP boundary. */
export async function createGuardedContext(options: GuardedContextOptions): Promise<GuardedPageContext> {
  await acquireContextSlot(options.slotSignal ?? options.signal);
  let sharedLease: Awaited<ReturnType<typeof acquireSharedBrowser>> | undefined;
  let dedicatedTunnel: Awaited<ReturnType<typeof createBrowserTunnel>> | undefined;
  let dedicatedBrowser: Browser | undefined;
  let context: BrowserContext | undefined;
  let closed = false;
  let lastError: PluginError | undefined;
  let closing: Promise<void> | undefined;
  const controllers = new Set<AbortController>();
  const popupStack: Page[] = [];

  const close = () => {
    if (closing) return closing;
    closed = true;
    releaseContextSlot();
    for (const controller of controllers) {
      controller.abort(options.signal?.aborted ? options.signal.reason : undefined);
    }
    controllers.clear();
    options.signal?.removeEventListener('abort', cancel);
    closing = (async () => {
      try {
        await context?.close().catch(() => {});
      } finally {
        try {
          await dedicatedBrowser?.close().catch(() => {});
        } finally {
          try {
            await dedicatedTunnel?.close().catch(() => {});
          } finally {
            await sharedLease?.release().catch(() => {});
          }
        }
      }
    })();
    return closing;
  };

  const cancel = () => {
    void close().catch(() => {});
  };
  options.signal?.addEventListener('abort', cancel, { once: true });

  try {
    if (
      options.maxResourceBytes !== undefined &&
      (!Number.isSafeInteger(options.maxResourceBytes) ||
        options.maxResourceBytes < 1 ||
        options.maxResourceBytes > 128 * 1024 * 1024)
    ) {
      throw failure('CONFIG');
    }
    if (
      options.userDataDirectory !== undefined &&
      (typeof options.userDataDirectory !== 'string' || !isAbsolute(options.userDataDirectory) || options.storageState !== undefined)
    ) {
      throw failure('CONFIG');
    }

    let tunnel: Awaited<ReturnType<typeof createBrowserTunnel>> | undefined;
    if (options.browserNetwork) {
      if (options.transport) throw failure('CONFIG');
      const webSocket = options.allowDeclaredWebSockets ? { domains: [...options.domains], lookup: options.lookup } : undefined;
      if (!options.userDataDirectory) {
        sharedLease = await acquireSharedBrowser(options.executablePath, webSocket);
        tunnel = sharedLease.tunnel;
      } else {
        dedicatedTunnel = await createBrowserTunnel(webSocket);
        tunnel = dedicatedTunnel;
      }
    } else if (!options.userDataDirectory) {
      dedicatedBrowser = await (await loadChromium()).launch({
        headless: true,
        executablePath: await resolveChromiumExecutable(options.executablePath),
        args: CHROMIUM_STEALTH_ARGS,
      });
    }

    if (closed) {
      throw options.signal?.aborted ? toAbortError(options.signal) : failure('CANCELLED');
    }

    const storage = options.storageState;
    const storageDomains = [...options.domains, ...(options.navigationDomains ?? [])];
    if (storage) {
      if (
        typeof storage !== 'object' ||
        Buffer.byteLength(JSON.stringify(storage)) > 1024 * 1024 ||
        storage.cookies.length > 1000 ||
        storage.origins.length > 64
      ) {
        throw failure('CONFIG');
      }
      for (const cookie of storage.cookies) {
        // 父域放宽只对来源自己的域名生效；导航域（登录、OAuth 跳转）保持原来的严格匹配。
        if (!cookieDomainAllowed(cookie.domain, options.domains) && !hostAllowed(cookie.domain.replace(/^\./, ''), storageDomains)) throw failure('BLOCKED');
      }
      for (const item of storage.origins) {
        const url = new URL(item.origin);
        if (
          url.origin !== item.origin ||
          url.protocol !== 'https:' ||
          url.username ||
          url.password ||
          url.port ||
          !hostAllowed(url.hostname, storageDomains) ||
          item.localStorage.length > 1000
        ) {
          throw failure('BLOCKED');
        }
      }
    }
    if (options.cookies?.some((cookie) => !cookieDomainAllowed(cookie.domain, options.domains))) {
      throw failure('BLOCKED');
    }

    if (options.userDataDirectory) {
      const launchNetwork = tunnel
        ? tunnel.launchOptions(CHROMIUM_STEALTH_ARGS)
        : { args: CHROMIUM_STEALTH_ARGS };
      context = await (await loadChromium()).launchPersistentContext(options.userDataDirectory, {
        headless: true,
        executablePath: await resolveChromiumExecutable(options.executablePath),
        ...launchNetwork,
        serviceWorkers: 'block',
        acceptDownloads: false,
        viewport: { width: 960, height: 540 },
        deviceScaleFactor: 1,
        userAgent: getSourceUserAgent(),
      });
    } else {
      const hostBrowser = sharedLease?.browser ?? dedicatedBrowser!;
      context = await hostBrowser.newContext({
        serviceWorkers: 'block',
        acceptDownloads: false,
        viewport: { width: 960, height: 540 },
        deviceScaleFactor: 1,
        storageState: storage,
        userAgent: getSourceUserAgent(),
      });
    }

    if (closed) {
      throw options.signal?.aborted ? toAbortError(options.signal) : failure('CANCELLED');
    }

    await context.addInitScript(STEALTH_INIT_SCRIPT);
    if (options.cookies?.length) await context.addCookies(options.cookies);

    // 经隧道时 WebSocket 由网络层按声明域名放行，不向页面注入替身（见 browser-tunnel.ts）。
    if (!tunnel) await context.routeWebSocket('**/*', (route) => {
      if (options.allowDeclaredWebSockets) {
        try {
          const wsUrl = new URL(route.url());
          if (
            wsUrl.protocol === 'wss:' &&
            !wsUrl.username &&
            !wsUrl.password &&
            !wsUrl.port &&
            hostAllowed(wsUrl.hostname, [...options.domains, ...(options.navigationDomains ?? [])])
          ) {
            // Validate public DNS before permitting WebSocket handshake (e.g. wss://*.web.telegram.org/apiws)
            void validateNetworkUrl('https://' + wsUrl.hostname + '/', options.domains, options.lookup ?? dns.lookup)
              .then(() => {
                route.connectToServer();
              })
              .catch(() => route.close());
            return;
          }
        } catch {}
      }
      route.close();
    });

    const attachInterception = async (targetPage: Page) => {
      targetPage.on('download', (download) => {
        void download.cancel();
      });
      targetPage.on('dialog', (dialog) => {
        void dialog.dismiss();
      });
      await interceptRequests(
        await context!.newCDPSession(targetPage),
        async (route) => {
          const controller = new AbortController();
          controllers.add(controller);
          const request = route.request();
          try {
            if (closed) throw options.signal?.aborted ? toAbortError(options.signal) : failure('CANCELLED');
            if ((request.redirectCount?.() ?? 0) > 5) throw failure('BLOCKED');
            const nested = Boolean(request.frame().parentFrame());
            const isStaticAsset =
              Boolean(tunnel) &&
              options.relaxStaticSubresources === true &&
              !request.isNavigationRequest() &&
              ['script', 'stylesheet', 'font', 'image'].includes(request.resourceType());

            const domains =
              (!request.isNavigationRequest() && options.resourceUrls?.has(request.url())) || isStaticAsset
                ? undefined
                : request.isNavigationRequest()
                  ? nested
                    ? [...options.domains, ...(options.navigationDomains ?? []), ...(options.frameDomains ?? [])]
                    : (options.navigationDomains ?? options.domains)
                  : [
                      ...options.domains,
                      ...(options.navigationDomains ?? []),
                      ...(options.frameDomains ?? []),
                      ...(options.resourceDomains ?? []),
                    ];

            const pinned = await validateNetworkUrl(request.url(), domains, options.lookup ?? dns.lookup);
            let headers = await request.allHeaders();
            let body = request.postDataBuffer();
            if (body && body.length > 2 * 1024 * 1024) throw failure('BLOCKED');
            const previous = request.redirectedFrom?.();
            if (previous) {
              const response = await previous.response();
              if (response) {
                const next = redirectRequest(
                  {
                    url: previous.url(),
                    method: previous.method(),
                    headers,
                    bodyBase64: previous.postDataBuffer()?.toString('base64'),
                    followRedirects: true,
                  },
                  new URL(previous.url()),
                  new URL(request.url()),
                  response.status(),
                );
                if (next.method !== request.method()) throw failure('BLOCKED');
                headers = next.headers ?? {};
                body = next.bodyBase64 === undefined ? null : Buffer.from(next.bodyBase64, 'base64');
              }
            }
            const input: NetworkRequest = {
              url: request.url(),
              method: request.method(),
              headers,
              bodyBase64: body?.toString('base64'),
              responseType: 'base64',
              followRedirects: false,
              signal: AbortSignal.any([
                controller.signal,
                AbortSignal.timeout(30000),
                ...(options.signal ? [options.signal] : []),
              ]),
            };
            if (tunnel) {
              tunnel.approve(pinned.target, pinned.addresses);
              await route.continueRequest!(options.prepareRequest ? await options.prepareRequest(input) : headers);
              return;
            }
            const effectiveDomains = domains ?? [pinned.target.hostname];
            if (options.prepareRequest) input.headers = await options.prepareRequest(input);
            const result = options.transport
              ? await options.transport(input, effectiveDomains)
              : await new NetworkBroker(
                  { domains: effectiveDomains } as PluginManifest,
                  undefined,
                  undefined,
                  undefined,
                  undefined,
                  options.maxResourceBytes ?? 32 * 1024 * 1024,
                ).request(input);
            await options.response?.({ url: input.url, method: request.method() }, result);
            const bytes = Buffer.from(result.body, 'base64');
            if (bytes.length > (options.maxResourceBytes ?? 32 * 1024 * 1024)) throw failure('PARSE');
            await route.fulfill({ status: result.status, headers: result.headers, body: bytes });
          } catch (error) {
            lastError = toPluginError(error);
            await route.abort().catch(() => {});
          } finally {
            controllers.delete(controller);
          }
        },
        (url) => context!.cookies([url]),
        undefined,
        undefined,
        tunnel
          ? {
              maxBytes: options.maxResourceBytes ?? 32 * 1024 * 1024,
              captureUrls: options.captureResponseUrls ?? options.resourceUrls,
              response: async (raw, response) => options.response?.(raw, response),
              error: (error) => {
                lastError = toPluginError(error);
              },
            }
          : undefined,
      );
    };

    const page = await context.newPage();
    page.on('popup', (popup) => {
      if (!options.allowPopups) {
        void popup.close().catch(() => {});
        return;
      }
      popupStack.push(popup);
      popup.once('close', () => {
        const idx = popupStack.indexOf(popup);
        if (idx >= 0) popupStack.splice(idx, 1);
      });
      void popup.setViewportSize({ width: 960, height: 540 }).catch(() => {});
      void attachInterception(popup).catch(() => {
        void popup.close().catch(() => {});
      });
    });

    await attachInterception(page);
    options.signal?.throwIfAborted();

    return {
      context,
      page,
      get activePage() {
        for (let i = popupStack.length - 1; i >= 0; i--) {
          const p = popupStack[i]!;
          if (!p.isClosed()) return p;
        }
        return page;
      },
      get lastError() {
        return lastError;
      },
      resumeRead(frames, hooks) {
        if (options.allowPopups || options.allowDeclaredWebSockets || closed) throw failure('BLOCKED');
        options.frameDomains = options.frameDomains?.filter(domain => frames.includes(domain));
        options.prepareRequest = hooks.prepareRequest;
        options.response = hooks.response;
        lastError = undefined;
      },
      resetError() {
        lastError = undefined;
      },
      close,
    };
  } catch (error) {
    await close();
    throw options.signal?.aborted ? toAbortError(options.signal) : error;
  }
}
