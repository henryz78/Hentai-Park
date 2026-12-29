// 管理登录和人工验证的受控浏览器。验证地址仅留在内存，前端凭所属会话的标识打开。
import { randomBytes } from 'node:crypto';
import { BrowserNetworkExecutor, createGuardedContext, type GuardedPageContext, type GuardedContextOptions } from '@hentai-park/browser-worker';
import {
  // 限制目标及导入的 Cookie 归属。
  hostAllowed,
  cookieDomainAllowed,
  // 判断当前主文档是否仍显示挑战或拒绝访问。
  inspectVerificationDocument,
  responseChallenge,
  // 读取插件宿主附带、不会被 JSON 序列化的验证上下文。
  verificationPage,
  // 关联目标站点、文档和插件身份。
  type VerificationPage,
  // 记录打开时的站点 Cookie，供完成时合并变更。
  type SourceBrowserCookie,
  type SourceBrowserInput,
  // 校验插件身份并管理按站点隔离的会话。
  type SourceHost,
} from '@hentai-park/source-host';
import type { PluginManifest } from '@hentai-park/source-contract';
import type { FastifyInstance, FastifyRequest } from 'fastify';

type Row = Record<string, unknown>;

// 验证入口和打开后的浏览器各有一段独立操作时间，失败页游标需要覆盖这两段时间。
export const verificationDurationMs = 15 * 60_000;

interface Login {
  verification: boolean;
  verificationId?: string;
  resumed?: { target: VerificationPage; cookies: string; claimed: boolean };
  initial: SourceBrowserCookie[];
  document?: { url: string; status: number; headers: Record<string, string>; navigation: number };
  navigation: number;
  id: string;
  source: string;
  owner: string;
  manifest: PluginManifest;
  context: GuardedPageContext;
  controller: AbortController;
  expires: number;
  artifact: string;
  timer: ReturnType<typeof setTimeout>;
  busy: boolean;
}

// 仅对比内存中的 Cookie 快照。只要站点凭据有变动，下一次读取就走最新的宿主会话。
const cookieSnapshot = (cookies: SourceBrowserCookie[]) => JSON.stringify(cookies.map(c => JSON.stringify([
  c.domain, c.path, c.name, c.value, Math.floor(c.expires), c.secure, c.httpOnly, c.sameSite ?? 'Lax',
])).sort());

const CAPTCHA_FRAME_DOMAINS = [
  'challenges.cloudflare.com',
  'google.com',
  'recaptcha.net',
  'hcaptcha.com',
  'newassets.hcaptcha.com',
];

const fail = (code: string, statusCode = 400, reason?: string) =>
  Object.assign(new Error('Source login ' + code), {
    code, statusCode, publicError: true, retryable: false,
    ...(reason ? { details: { reason } } : {}),
  });

// 同一检查用于状态提示和实际提交。只有提交会再次确认页面稳定并合并本站 Cookie。
async function inspectVerification(session: Login) {
  const doc = session.document;
  if (!doc) return { state: 'loading' } as const;
  const declaration = session.manifest.network?.confirmation;
  const view = session.context.page;
  const page = await view.evaluate(inspectVerificationDocument, { readySelector: declaration?.readySelector });
  if (doc !== session.document || doc.navigation !== session.navigation) return { state: 'loading' } as const;
  const current = new URL(page.url);
  if (current.protocol !== 'https:' || current.port || current.username || current.password ||
      !hostAllowed(current.hostname, session.manifest.domains) || new URL(doc.url).origin !== current.origin) {
    return { state: 'denied' } as const;
  }
  const code = responseChallenge({ ...doc, body: page.html, embedded: page.embedded });
  if (code === 'BLOCKED') return { state: 'blocked' } as const;
  if (code) return { state: 'challenge' } as const;
  if (doc.status === 429) return { state: 'limited' } as const;
  if (doc.status === 401) return { state: 'login' } as const;
  if (doc.status === 403 || doc.status === 402) return { state: 'denied' } as const;
  if (doc.status >= 400) return { state: 'failed' } as const;
  if (doc.status < 200 || doc.status >= 300 || page.ready !== 'complete') return { state: 'loading' } as const;
  if (!page.hasText || (declaration && (await view.locator(declaration.selector).filter({ visible: true }).count() ||
      (declaration.readySelector && !await view.locator(declaration.readySelector).count())))) {
    return { state: 'pending' } as const;
  }
  if (declaration?.requiredCookies?.length) {
    const active = await session.context.context.cookies(page.url);
    if (declaration.requiredCookies.some(name => !active.some(c => c.name === name && c.value))) {
      return { state: 'pending' } as const;
    }
  }
  if (doc !== session.document || view.url() !== page.url) return { state: 'loading' } as const;
  return { state: 'ready', documentId: page.documentId, url: page.url } as const;
}

export class SourceLogins {
  private readonly sessions = new Map<string, Login>();
  private readonly targets = new Map<string, VerificationPage & { owner: string; expires: number }>();

  /** 同一失败可能由多个页面共享，各会话获得独立标识，不改变共享错误和分页缓存。 */
  offer(value: object, owner: string) {
    if (!(verificationPage in value)) return;
    const target = value[verificationPage] as VerificationPage;
    const now = Date.now();
    for (const [key, item] of this.targets) {
      if (item.expires <= now) this.targets.delete(key);
    }
    // 与现有登录会话寿命一致，并限制同时保留的失败地址数量。
    if (this.targets.size >= 1024) this.targets.delete(this.targets.keys().next().value!);
    const id = randomBytes(24).toString('base64url');
    this.targets.set(id, { ...target, owner, expires: now + verificationDurationMs });
    return id;
  }
  private readonly creating = new Map<string, { source: string; controller: AbortController }>();

  constructor(
    readonly host: SourceHost,
    private readonly factory: typeof createGuardedContext = createGuardedContext,
    private readonly contextOptions: Pick<GuardedContextOptions, 'executablePath' | 'lookup' | 'transport'> & {
      adultConfirmed?: () => boolean;
      onChanged?: (source: string, phase: 'before' | 'after', verification: boolean) => Promise<void>;
    } = {},
  ) {}

  async create(source: string, owner: string, verification = false, verificationId?: string, controller = new AbortController()) {
    const record = this.host.registry.get(source);
    const account = record?.manifest.account;
    if (!record?.enabled || (!verification && !account?.loginUrl)) throw fail('UNSUPPORTED', 422);
    const artifact = record.sha256 ?? record.packagePath;
    const target = verificationId ? this.targets.get(verificationId) : undefined;
    if (verificationId !== undefined && (!verification || !target || target.source !== source ||
        target.owner !== owner || target.artifact !== artifact || target.expires <= Date.now())) {
      throw fail('VERIFICATION_EXPIRED', 409);
    }
    if (verification && record.manifest.network?.confirmation && !this.contextOptions.adultConfirmed?.()) {
      throw fail('CONFIRM_REQUIRED', 409);
    }
    // Replace any stale session owned by the same user instead of failing with 429
    const previousOwned = [...this.sessions.values()].find((s) => s.owner === owner);
    if (previousOwned) await this.close(previousOwned.id);
    if (this.sessions.size + this.creating.size >= 6 || this.creating.has(owner)) throw fail('RATE_LIMITED', 429);

    const manifest = record.manifest;
    if (controller.signal.aborted) throw fail('CANCELLED', 499);
    this.creating.set(owner, { source, controller });
    try {
      const initial = await this.host.browserCookies(source);
      const navDomains = [...manifest.domains, ...(!verification ? (account?.loginDomains ?? []) : [])];
      const context = await this.factory({
        ...this.contextOptions,
        browserNetwork: !this.contextOptions.transport,
        relaxStaticSubresources: true,
        allowPopups: !verification && Boolean(account?.loginDomains?.length || account?.loginUrl),
        allowDeclaredWebSockets: !verification,
        domains: manifest.domains,
        navigationDomains: navDomains,
        frameDomains: [...(manifest.frameDomains ?? []), ...CAPTCHA_FRAME_DOMAINS, ...(!verification ? (account?.loginDomains ?? []) : [])],
        cookies: initial,
        signal: controller.signal,
      });
      if (controller.signal.aborted) {
        await context.close();
        throw fail('CANCELLED', 499);
      }
      const id = randomBytes(24).toString('base64url');
      const timer = setTimeout(() => {
        void this.close(id);
      }, verificationDurationMs);
      timer.unref();
      const session: Login = {
        verification,
        verificationId,
        initial,
        id,
        source,
        owner,
        manifest,
        controller,
        context,
        artifact,
        expires: Date.now() + verificationDurationMs,
        timer,
        busy: false,
        navigation: 0,
      };
      this.sessions.set(id, session);
      let currentRequest: object | undefined;
      context.page.on('request', (request) => {
        if (request.isNavigationRequest() && request.frame() === context.page.mainFrame()) {
          currentRequest = request;
          session.navigation++;
          session.document = undefined;
        }
      });
      context.page.on('response', (response) => {
        if (currentRequest !== response.request()) return;
        // 同步读取非敏感响应头，旧导航不会覆盖当前文档，也不在会话中缓存 Set-Cookie。
        const headers = response.headers();
        session.document = {
          url: response.url(), status: response.status(), navigation: session.navigation,
          headers: { 'content-type': headers['content-type'] ?? '', 'cf-mitigated': headers['cf-mitigated'] ?? '' },
        };
      });
      try {
        await context.page.goto(
          verification ? (target?.url ?? manifest.homepage) : account!.loginUrl!,
          { waitUntil: 'domcontentloaded', timeout: 35000 },
        );
        if (controller.signal.aborted) throw fail('CANCELLED', 499);
        return {
          loginId: id,
          state: 'active',
          expiresAt: session.expires,
          frameUrl: '/api/v1/source-logins/' + id + '/frame',
        };
      } catch (error) {
        const cancelled = controller.signal.aborted;
        const blocked = context.lastError?.code === 'BLOCKED';
        await this.close(id);
        // Playwright 的导航错误消息含原始网址，只向前端报告可识别的失败类别。
        if (verification && error instanceof Error) {
          if (cancelled) throw fail('CANCELLED', 499);
          if (blocked && error.message.includes('net::ERR_BLOCKED_BY_CLIENT')) throw fail('BLOCKED', 403);
          if (error.message.includes('net::ERR_')) throw fail('NETWORK', 502);
        }
        throw error;
      }
    } finally {
      this.creating.delete(owner);
    }
  }

  get(id: string, owner: string) {
    const session = this.sessions.get(id);
    const record = session ? this.host.registry.get(session.source) : undefined;
    if (!session || session.resumed || session.owner !== owner) throw fail('NOT_FOUND', 404);
    if (!record?.enabled || (record.sha256 ?? record.packagePath) !== session.artifact || Date.now() >= session.expires) {
      void this.close(id);
      throw fail('CONFIG', 409);
    }
    return session;
  }

  // 原页面只交给同一实例会话中、同一插件版本和读取参数对应的一个 GET。
  // 不从浏览器复制本地存储，也不接受客户端传入的 URL 或请求头。
  resume(owner: string, key: string) {
    const session = [...this.sessions.values()].find(s => s.owner === owner && s.resumed?.target.readKey === key);
    const grant = session?.resumed;
    if (!session || !grant || grant.claimed || Date.now() >= session.expires) return;
    return (input: SourceBrowserInput) => {
      const { request, source } = input;
      if (grant.claimed || this.sessions.get(session.id) !== session || Date.now() >= session.expires ||
          source !== session.source || request.url !== grant.target.url || (request.method ?? 'GET').toUpperCase() !== 'GET' ||
          request.body != null || request.bodyBase64 != null || request.connectAddress || input.resource) return;
      const record = this.host.registry.get(source);
      if (!record?.enabled || (record.sha256 ?? record.packagePath) !== grant.target.artifact ||
          cookieSnapshot(input.cookies) !== grant.cookies || session.context.page.isClosed() ||
          (session.manifest.network?.confirmation && !this.contextOptions.adultConfirmed?.())) {
        void this.close(session.id);
        return;
      }
      grant.claimed = true;
      clearTimeout(session.timer);
      const executor = new BrowserNetworkExecutor(this.contextOptions);
      return executor.resumeVerifiedRead(input, session.context, session.controller.signal)
        .finally(() => this.close(session.id));
    };
  }

  private async retainForRead(session: Login, target: VerificationPage) {
    // 停止验证页的脚本和网络活动。只短暂保留同一浏览器标签页，避免把该状态放进共享池。
    await session.context.page.goto('about:blank', { waitUntil: 'commit', timeout: 2000 });
    // 使用合并后的本站快照。移除第三方 Cookie 及验证期间发生冲突的旧值。
    const cookies = await this.host.browserCookies(session.source);
    await session.context.context.clearCookies();
    if (cookies.length) await session.context.context.addCookies(cookies);
    this.get(session.id, session.owner);
    session.resumed = { target, cookies: cookieSnapshot(cookies), claimed: false };
    clearTimeout(session.timer);
    session.expires = Date.now() + 15_000;
    session.timer = setTimeout(() => void this.close(session.id), 15_000);
    session.timer.unref();
  }

  async frame(id: string, owner: string) {
    const session = this.get(id, owner);
    const activePage = session.context.activePage ?? session.context.page;
    const frame = await activePage.screenshot({ type: 'jpeg', quality: 80, timeout: 10000 });
    this.get(id, owner);
    if (frame.length > 2 * 1024 * 1024) throw fail('PARSE', 502);
    return frame;
  }

  async status(id: string, owner: string) {
    const session = this.get(id, owner);
    const activePage = session.context.activePage ?? session.context.page;
    const verificationState = session.verification
      ? await inspectVerification(session).then(result => result.state, () => 'loading')
      : undefined;
    let readyToComplete = verificationState === 'ready';
    if (!session.verification && session.manifest.account) {
      try {
        const account = session.manifest.account;
        const url = new URL(account.cookieUrl ?? account.loginUrl!);
        const cookies = (await session.context.context.cookies([url.href])).filter((c) =>
          cookieDomainAllowed(c.domain, session.manifest.domains) && Boolean(c.value),
        );
        const hasRequiredCookies =
          (account.requiredCookies ?? []).length > 0 &&
          (account.requiredCookies ?? []).every((reqName) => cookies.some((c) => c.name === reqName));
        readyToComplete = hasRequiredCookies;
      } catch {}
    }
    this.get(id, owner);
    return {
      loginId: session.id,
      state: 'active',
      // 验证页地址可能包含关键词和私有参数，界面只需显示站点来源。
      url: session.verification ? new URL(activePage.url()).origin : activePage.url(),
      popupOpen: activePage !== session.context.page,
      verificationState,
      readyToComplete,
      expiresAt: session.expires,
    };
  }

  async control(id: string, owner: string, value: unknown) {
    const session = this.get(id, owner);
    if (session.busy) throw fail('CONFLICT', 409);
    if (!value || typeof value !== 'object' || Array.isArray(value)) throw fail('BAD_REQUEST');
    const body = value as Row;
    const page = session.context.activePage ?? session.context.page;
    const validCoord = (x: unknown, y: unknown) =>
      Number.isFinite(x) && Number.isFinite(y) && Number(x) >= 0 && Number(y) >= 0 && Number(x) <= 960 && Number(y) <= 540;

    session.busy = true;
    try {
      if (body.action === 'click') {
        if (!validCoord(body.x, body.y)) throw fail('BAD_REQUEST');
        await page.mouse.click(Number(body.x), Number(body.y));
      } else if (body.action === 'move') {
        if (!validCoord(body.x, body.y)) throw fail('BAD_REQUEST');
        await page.mouse.move(Number(body.x), Number(body.y));
      } else if (body.action === 'down') {
        if (!validCoord(body.x, body.y)) throw fail('BAD_REQUEST');
        await page.mouse.move(Number(body.x), Number(body.y));
        await page.mouse.down();
      } else if (body.action === 'up') {
        if (!validCoord(body.x, body.y)) throw fail('BAD_REQUEST');
        await page.mouse.move(Number(body.x), Number(body.y));
        await page.mouse.up();
      } else if (body.action === 'drag') {
        if (!validCoord(body.fromX, body.fromY) || !validCoord(body.toX, body.toY)) throw fail('BAD_REQUEST');
        await page.mouse.move(Number(body.fromX), Number(body.fromY));
        await page.mouse.down();
        await page.mouse.move(Number(body.toX), Number(body.toY), { steps: 12 });
        await page.mouse.up();
      } else if (body.action === 'type') {
        if (
          typeof body.text !== 'string' ||
          !body.text ||
          body.text.length > 4096 ||
          /[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/.test(body.text)
        ) {
          throw fail('BAD_REQUEST');
        }
        await page.keyboard.insertText(body.text);
      } else if (body.action === 'key') {
        if (
          ![
            'Tab',
            'Shift+Tab',
            'Enter',
            'Escape',
            'Backspace',
            'Delete',
            'ArrowUp',
            'ArrowDown',
            'ArrowLeft',
            'ArrowRight',
            'Control+A',
            'Meta+A',
            'Space',
          ].includes(String(body.key))
        ) {
          throw fail('BAD_REQUEST');
        }
        await page.keyboard.press(String(body.key));
      } else if (body.action === 'scroll') {
        if (!Number.isFinite(body.deltaY) || Math.abs(Number(body.deltaY)) > 2160) throw fail('BAD_REQUEST');
        await page.mouse.wheel(Number.isFinite(body.deltaX) ? Number(body.deltaX) : 0, Number(body.deltaY));
      } else {
        throw fail('BAD_REQUEST');
      }
      return { state: 'active' };
    } finally {
      session.busy = false;
    }
  }

  async complete(id: string, owner: string) {
    const session = this.get(id, owner);
    if (session.busy) throw fail('CONFLICT', 409);
    session.busy = true;
    try {
      if (session.verification) {
        if (session.manifest.network?.confirmation && !this.contextOptions.adultConfirmed?.()) {
          throw fail('CONFIRM_REQUIRED', 409);
        }
        const doc = session.document;
        if (!doc) throw fail('VERIFICATION_REQUIRED', 409);
        const declaration = session.manifest.network?.confirmation;
        const checkCurrent = () => {
          this.get(id, owner);
          if (session.controller.signal.aborted) throw fail('CANCELLED', 499);
          if (doc !== session.document || doc.navigation !== session.navigation) throw fail('VERIFICATION_REQUIRED', 409);
          if (declaration && !this.contextOptions.adultConfirmed?.()) throw fail('CONFIRM_REQUIRED', 409);
        };
        const inspect = async () => {
          checkCurrent();
          const page = await inspectVerification(session);
          checkCurrent();
          switch (page.state) {
            case 'blocked': throw fail('BLOCKED', 403, 'FIREWALL_BLOCKED');
            case 'denied': throw fail('BLOCKED', 403);
            case 'limited': throw fail('RATE_LIMITED', 429);
            case 'login': throw fail('LOGIN_REQUIRED', 409);
            case 'failed': throw fail('HTTP', 502);
            case 'challenge': throw fail('CLOUDFLARE', 409, 'SITE_CHALLENGE');
            case 'ready': return page;
            default: throw fail('VERIFICATION_REQUIRED', 409);
          }
        };
        const first = await inspect();
        await new Promise((resolve) => setTimeout(resolve, 500));
        const second = await inspect();
        if (first.documentId !== second.documentId || first.url !== second.url) throw fail('VERIFICATION_REQUIRED', 409);
        const cookies = (await session.context.context.cookies()).filter((c) =>
          cookieDomainAllowed(c.domain, session.manifest.domains),
        );
        checkCurrent();
        await this.contextOptions.onChanged?.(session.source, 'before', true);
        checkCurrent();
        if (session.context.page.url() !== second.url) throw fail('VERIFICATION_REQUIRED', 409);
        await this.host.completeVerification(session.source, cookies, session.initial, session.controller.signal);
        const target = session.verificationId && this.targets.get(session.verificationId);
        if (session.verificationId) this.targets.delete(session.verificationId);
        if (target && target.readKey && session.context.resumeRead && session.document === doc &&
            session.context.page.url() === second.url &&
            new URL(target.url).origin === new URL(second.url).origin) {
          await this.retainForRead(session, target).catch(() => this.close(id));
        } else {
          await this.close(id);
        }
        try {
          await this.contextOptions.onChanged?.(session.source, 'after', true);
        } catch (error) {
          await this.close(id);
          throw error;
        }
        return { source: session.source, status: 'completed', verification: 'completed' };
      }

      const account = session.manifest.account!;
      const url = new URL(account.cookieUrl ?? account.loginUrl!);
      const cookieUrls = new Set([
        url.href,
        session.manifest.homepage,
        ...session.manifest.domains.map((domain) => 'https://' + domain.replace(/^\*\./, '') + '/'),
      ]);
      for (const cookie of await this.host.browserCookies(session.source)) {
        cookieUrls.add('https://' + cookie.domain.replace(/^\./, '') + '/');
      }
      for (const page of session.context.context.pages()) {
        for (const frame of page.frames()) {
          try {
            const address = new URL(frame.url());
            if (address.protocol === 'https:' && hostAllowed(address.hostname, session.manifest.domains)) {
              cookieUrls.add(address.href);
            }
          } catch {}
        }
      }
      // Filter strictly to declared source domains (ignore third-party OAuth cookies left in the browser context)
      const cookies = (await session.context.context.cookies([...cookieUrls])).filter((cookie) =>
        cookieDomainAllowed(cookie.domain, session.manifest.domains),
      );
      if (cookies.length > 1000) throw fail('CONFIG');
      const values: Record<string, string> = {};
      for (const cookie of await session.context.context.cookies([url.href])) {
        if (cookieDomainAllowed(cookie.domain, session.manifest.domains) && cookie.value) {
          values[cookie.name] = cookie.value;
        }
      }
      const keys = account.localStorageKeys ?? [];
      const storagePage = session.context.context.pages().find((page) => {
        try {
          return new URL(page.url()).origin === url.origin;
        } catch {
          return false;
        }
      });
      const storage =
        keys.length && storagePage
          ? await storagePage.evaluate(
              ({ keys, origin }) => {
                const result: Record<string, string> = {};
                if (location.origin !== origin) return result;
                for (const key of keys) {
                  const value = localStorage.getItem(key);
                  if (value !== null) result[key] = value;
                }
                return result;
              },
              { keys, origin: url.origin },
            )
          : {};
      for (const key of keys) {
        const value = storage[key];
        if (value !== undefined) {
          if (value.length > 128000) throw fail('CONFIG', 413);
          values[key] = value;
        }
      }
      if (account.type === 'session' && account.fields?.some((field) => field.key === 'session') && keys.length && !keys.includes('session')) {
        values.session = JSON.stringify(storage);
      }
      if (Buffer.byteLength(JSON.stringify(values)) > 128000) throw fail('CONFIG', 413);
      if (!Object.keys(values).length || (keys.length && !keys.some((key) => values[key])) || (account.requiredCookies ?? []).some((key) => !values[key])) {
        throw fail('LOGIN_REQUIRED', 409);
      }
      await this.contextOptions.onChanged?.(session.source, 'before', false);
      const result = await this.host.loginBrowser(session.source, cookies, values, { signal: session.controller.signal });
      if (!result.loggedIn && !(result.verified === false && result.configured === true)) throw fail('LOGIN_REQUIRED', 409);
      await this.close(id);
      await this.contextOptions.onChanged?.(session.source, 'after', false);
      return { source: session.source, status: 'completed', account: result };
    } finally {
      session.busy = false;
    }
  }

  async close(id: string) {
    const session = this.sessions.get(id);
    if (!session) return;
    this.sessions.delete(id);
    clearTimeout(session.timer);
    session.controller.abort();
    await session.context.close();
  }

  async revoke(owner: string) {
    for (const [key, item] of this.targets) if (item.owner === owner) this.targets.delete(key);
    this.creating.get(owner)?.controller.abort();
    await Promise.all([...this.sessions.values()].filter((session) => session.owner === owner).map((session) => this.close(session.id)));
  }

  async revokeSource(source: string) {
    for (const [key, item] of this.targets) if (item.source === source) this.targets.delete(key);
    for (const pending of this.creating.values()) {
      if (pending.source === source) pending.controller.abort();
    }
    await Promise.all([...this.sessions.values()].filter((session) => session.source === source).map((session) => this.close(session.id)));
  }

  async closeAll() {
    this.targets.clear();
    for (const pending of this.creating.values()) pending.controller.abort();
    await Promise.all([...this.sessions.keys()].map((id) => this.close(id)));
  }
}

export function registerSourceLoginRoutes(
  app: FastifyInstance,
  logins: SourceLogins,
  options: { sessionId: (request: FastifyRequest) => string; restorePrivate?: (source: string) => Promise<void> },
) {
  app.post('/api/v1/sources/:key/login-browser', async (request) => {
    const source = String((request.params as Row).key);
    const body = request.body as Row | undefined;
    if (body && Object.keys(body).some((key) => key !== 'requestKey')) throw fail('BAD_REQUEST');
    await options.restorePrivate?.(source);
    return logins.create(source, options.sessionId(request));
  });
  app.post('/api/v1/sources/:key/verify-browser', async (request, reply) => {
    const source = String((request.params as Row).key);
    const body = request.body as Row | undefined;
    if (body && (Object.keys(body).some((key) => key !== 'requestKey' && key !== 'verificationId') ||
        (body.verificationId !== undefined && (typeof body.verificationId !== 'string' || !/^[\w-]{32}$/.test(body.verificationId))))) {
      throw fail('BAD_REQUEST');
    }
    await options.restorePrivate?.(source);
    const owner = options.sessionId(request);
    // 取消尚在加载的窗口只影响这次打开，不能让同一批搜索的其他验证入口失效。
    const controller = new AbortController();
    const cancel = () => controller.abort();
    const closed = () => {
      if (!reply.raw.writableEnded) cancel();
    };
    request.raw.once('aborted', cancel);
    reply.raw.once('close', closed);
    try {
      if (request.raw.aborted) throw fail('CANCELLED', 499);
      return await logins.create(source, owner, true, body?.verificationId as string | undefined, controller);
    } finally {
      request.raw.off('aborted', cancel);
      reply.raw.off('close', closed);
    }
  });
  app.get('/api/v1/source-logins/:id/frame', async (request, reply) =>
    reply
      .header('cache-control', 'no-store')
      .type('image/jpeg')
      .send(await logins.frame(String((request.params as Row).id), options.sessionId(request))),
  );
  app.get('/api/v1/source-logins/:id/status', async (request) =>
    logins.status(String((request.params as Row).id), options.sessionId(request)),
  );
  app.post('/api/v1/source-logins/:id/control', async (request) =>
    logins.control(String((request.params as Row).id), options.sessionId(request), request.body),
  );
  app.post('/api/v1/source-logins/:id/complete', async (request) => {
    const body = request.body as Row | undefined;
    if (body && Object.keys(body).some((key) => key !== 'requestKey')) throw fail('BAD_REQUEST');
    return logins.complete(String((request.params as Row).id), options.sessionId(request));
  });
  app.delete('/api/v1/source-logins/:id', async (request) => {
    const id = String((request.params as Row).id);
    logins.get(id, options.sessionId(request));
    await logins.close(id);
    return { status: 'completed' };
  });
  app.addHook('preClose', () => logins.closeAll());
}
