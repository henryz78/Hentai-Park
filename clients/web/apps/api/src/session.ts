import { createHash, randomBytes, scryptSync, timingSafeEqual } from 'node:crypto';
import { isIPv4, isIPv6 } from 'node:net';
import type { FastifyInstance, FastifyReply, FastifyRequest } from 'fastify';

type Session = {
  id: string;
  origin?: string;
  publicId: string;
  csrf: string;
  expiresAt: number;
  activeAt: number;
  locked: boolean;
  tabs: Map<string, { visible: boolean; at: number }>;
  hiddenAt?: number;
};

export interface SecuritySettingsSnapshot {
  appLockEnabled: boolean;
  appLockTimeoutMs: number;
  appLockPinHash?: string;
}

export interface SessionOptions {
  sessionMode?: 'local' | 'server';
  authToken?: string;
  account?: { username: string; passwordHash: string };
  saveAccount?: (account: { username: string; passwordHash: string }) => void;
  allowedOrigin?: string;
  securitySettings?: () => SecuritySettingsSnapshot;
  saveAppLockPinHash?: (hash: string | null) => void;
}

export class SessionConfigError extends Error {
  readonly code: 'INVALID_SESSION_MODE' | 'INVALID_HOST' | 'INVALID_AUTH_TOKEN' | 'INVALID_ALLOWED_ORIGIN';
  readonly detail?: string;

  constructor(code: SessionConfigError['code'], detail?: string) {
    super(detail ? `${code}: ${detail}` : code);
    this.code = code;
    this.detail = detail;
  }
}

function privateAddress(address: string) {
  // A dual-stack listener may report IPv4 peers as IPv4-mapped IPv6.
  const hostname = address.replace(/^::ffff:/, '');
  if (isIPv6(hostname)) return hostname === '::1' || /^f[cd][0-9a-f]{2}:/.test(hostname);
  if (!isIPv4(hostname)) return false;
  const [a, b] = hostname.split('.').map(Number);
  return (
    a === 127 ||
    a === 10 ||
    (a === 172 && b >= 16 && b <= 31) ||
    (a === 192 && b === 168) ||
    (a === 100 && b >= 64 && b <= 127)
  );
}

function privateHost(hostname: string) {
  if (hostname === 'localhost') return true;
  if (hostname.startsWith('[')) {
    const ip = hostname.slice(1, -1);
    return !ip.startsWith('::ffff:') && privateAddress(ip);
  }
  return privateAddress(hostname);
}

// Use the configured browser origin, never forwarding headers or the container's listen address.
export function serverOrigin(value?: string): URL {
  // Check the raw authority too: URL normalizes dot segments and abbreviated IPv4 addresses.
  const authority = value?.match(/^https?:\/\/(\[[a-f\d:.]+\]|[^:/?#@\\\s%,*]+)(?::\d+)?\/?$/i);
  const url = URL.parse(value ?? '');
  if (!authority || !url || url.port === '0' || (isIPv4(url.hostname) && authority[1] !== url.hostname)) {
    throw new SessionConfigError(
      'INVALID_ALLOWED_ORIGIN',
      'Each WEB_ALLOWED_ORIGIN entry must be a bare origin such as http://192.168.1.50:8787 or https://park.example.org (no path, query, or credentials).',
    );
  }
  if (url.protocol === 'http:' && !privateHost(url.hostname)) {
    throw new SessionConfigError(
      'INVALID_ALLOWED_ORIGIN',
      'HTTP WEB_ALLOWED_ORIGIN only accepts localhost or private IP addresses (10/8, 172.16/12, 192.168/16, 100.64/10, fc00::/7). Leave it empty for direct LAN HTTP, or use https:// behind a reverse proxy for domains/hostnames.',
    );
  }
  return url;
}

export function serverOrigins(value?: string): URL[] {
  if (!value) return [];
  const origins = value.split(',').map((entry) => serverOrigin(entry.trim()));
  // Host selects the entry even for requests without Origin. Cookies also ignore ports.
  if (new Set(origins.map((url) => url.hostname)).size !== origins.length) {
    throw new SessionConfigError('INVALID_ALLOWED_ORIGIN', 'Use a different hostname for each WEB_ALLOWED_ORIGIN entry.');
  }
  return origins;
}

export function validateCredential(token?: string) {
  if (
    !token ||
    token.trim().length < 16 ||
    token.length > 4096 ||
    /[\r\n]/.test(token) ||
    token === 'replace-with-at-least-32-random-characters' ||
    token === 'replace-with-your-own-long-random-credential'
  ) {
    throw new SessionConfigError('INVALID_AUTH_TOKEN');
  }
}

const failure = (statusCode: number, code: string) =>
  Object.assign(new Error(code), { statusCode, code, causeCategory: 'validation', publicError: true });

function serverRequestOrigin(request: FastifyRequest, origins: URL[]): URL {
  // A legacy single HTTPS proxy may rewrite Host. Multiple entries require the original Host.
  if (origins.length === 1 && origins[0]?.protocol === 'https:') return origins[0];
  const host = request.headers.host?.toLowerCase();
  if (origins.length) {
    const external = origins.find((url) => {
      if (url.host === host) return true;
      const defaultPort = url.protocol === 'https:' ? '443' : '80';
      return !url.port && host === `${url.hostname}:${defaultPort}`;
    });
    // HTTP entries were restricted to private hosts at startup. Also check the actual peer.
    if (!external || (external.protocol === 'http:' && !privateAddress(request.ip))) {
      throw failure(403, 'ORIGIN_FORBIDDEN');
    }
    return external;
  }
  // Unconfigured direct HTTP. Never infer a public origin from Host or forwarding headers.
  const direct = host && URL.parse(`http://${host}`);
  if (!direct || direct.host !== host || direct.port === '0' ||
      !privateHost(direct.hostname) || !privateAddress(request.ip)) {
    throw failure(403, 'ORIGIN_FORBIDDEN');
  }
  return direct;
}

function cookies(request: FastifyRequest) {
  return Object.fromEntries(
    String(request.headers.cookie ?? '')
      .split(';')
      .map((part) => {
        const at = part.indexOf('=');
        if (at < 0) return ['', ''];
        return [part.slice(0, at).trim(), part.slice(at + 1)];
      })
      .filter(([k]) => Boolean(k)),
  );
}

export function hashAppLockPin(pin: string): string {
  const salt = randomBytes(16).toString('base64url');
  const derived = scryptSync(pin, salt, 32).toString('base64url');
  return `scrypt$${salt}$${derived}`;
}

export function verifyAppLockPin(pin: string, stored?: string): boolean {
  if (!stored || !pin || pin.length > 256) return false;
  if (stored.startsWith('scrypt$')) {
    const [, salt, expected] = stored.split('$');
    if (!salt || !expected) return false;
    const actual = scryptSync(pin, salt, 32);
    const expBuf = Buffer.from(expected, 'base64url');
    return actual.length === expBuf.length && timingSafeEqual(actual, expBuf);
  }
  const actual = createHash('sha256').update(pin).digest();
  const expBuf = Buffer.from(stored, 'hex');
  return actual.length === expBuf.length && timingSafeEqual(actual, expBuf);
}

export function installSessions(
  app: FastifyInstance,
  options: SessionOptions,
  revoked: (id: string) => void,
) {
  const mode = options.sessionMode ?? (process.env.WEB_SESSION_MODE === 'server' ? 'server' : 'local');
  const sessions = new Map<string, Session>();
  const attached = new WeakMap<FastifyRequest, Session>();
  const credential = options.authToken ?? process.env.AUTH_TOKEN;
  const configured = options.allowedOrigin ?? process.env.WEB_ALLOWED_ORIGIN;
  const origins = mode === 'server' ? serverOrigins(configured) : [];
  const requestOrigins = new WeakMap<FastifyRequest, URL>();
  let account = mode === 'server' ? options.account : undefined;
  if (mode === 'server' && !account) validateCredential(credential);

  const canLock = (security?: SecuritySettingsSnapshot) =>
    Boolean(
      security?.appLockEnabled &&
        (Boolean(security.appLockPinHash) || mode === 'server' || Boolean(credential)),
    );

  const setCookies = (reply: FastifyReply, session?: Session) => {
    const secure = requestOrigins.get(reply.request)?.protocol === 'https:' ? '; Secure' : '';
    const attributes = `SameSite=Strict${secure}; Max-Age=${session ? 43200 : 0}`;
    reply.header('set-cookie', [
      `hp_session=${session?.id ?? ''}; Path=/; HttpOnly; ${attributes}`,
      `hp_csrf=${session?.csrf ?? ''}; Path=/; ${attributes}`,
    ]);
  };

  const create = (reply: FastifyReply, startLocked = false) => {
    const value: Session = {
      tabs: new Map(),
      origin: requestOrigins.get(reply.request)?.origin,
      id: randomBytes(32).toString('base64url'),
      publicId: randomBytes(16).toString('base64url'),
      csrf: randomBytes(32).toString('base64url'),
      expiresAt: Date.now() + 12 * 60 * 60 * 1000,
      activeAt: Date.now(),
      locked: startLocked,
    };
    sessions.set(value.id, value);
    setCookies(reply, value);
    return value;
  };

  const drop = (id: string) => {
    sessions.delete(id);
    revoked(id);
  };

  const verifyCredential = (supplied: string, security?: SecuritySettingsSnapshot): boolean => {
    if (!supplied || supplied.length > 4096) return false;
    if (security?.appLockPinHash && verifyAppLockPin(supplied, security.appLockPinHash)) {
      return true;
    }
    if (account) return verifyAppLockPin(supplied, account.passwordHash);
    return Boolean(
      credential &&
      Buffer.byteLength(supplied) === Buffer.byteLength(credential) &&
      timingSafeEqual(Buffer.from(supplied), Buffer.from(credential)),
    );
  };

  app.addHook('onRequest', async (request, reply) => {
    // Use the router's matched template for every access decision, including public routes.
    const path = request.routeOptions.url;
    const external = mode === 'server' && path !== '/health' ? serverRequestOrigin(request, origins) : undefined;
    if (!path?.startsWith('/api/v1/')) return;
    if (request.headers['sec-fetch-site'] === 'cross-site') throw failure(403, 'ORIGIN_FORBIDDEN');
    if (external) requestOrigins.set(request, external);
    if (mode === 'local') {
      let hostname: string;
      try {
        hostname = new URL(`http://${request.headers.host}`).hostname;
      } catch {
        throw failure(403, 'ORIGIN_FORBIDDEN');
      }
      if (!['localhost', '127.0.0.1', '[::1]'].includes(hostname)) throw failure(403, 'ORIGIN_FORBIDDEN');
    }
    const now = Date.now();
    for (const [id, value] of sessions) if (value.expiresAt <= now) drop(id);
    const cookie = cookies(request);
    let current = sessions.get(cookie.hp_session ?? '');
    if (current && current.origin !== external?.origin) current = undefined;
    const security = options.securitySettings?.();

    if (
      current &&
      canLock(security) &&
      current.hiddenAt !== undefined &&
      now - current.hiddenAt >= (security?.appLockTimeoutMs ?? 0)
    ) {
      current.locked = true;
    }

    if (!current && mode === 'local') {
      current = create(reply, canLock(security));
    }
    if (current) attached.set(request, current);

    const sessionPublicEndpoints = [
      '/api/v1/session',
      '/api/v1/session/login',
      '/api/v1/session/unlock',
      '/api/v1/session/logout',
      '/api/v1/session/activity',
    ];
    if (!current && !['/api/v1/session', '/api/v1/session/login'].includes(path)) {
      throw failure(401, 'AUTH');
    }
    if (current?.locked && !sessionPublicEndpoints.includes(path)) {
      throw failure(423, 'APP_LOCKED');
    }

    const write = !['GET', 'HEAD', 'OPTIONS'].includes(request.method);
    if (write) {
      const origin = request.headers.origin;
      const expected = external?.origin ?? configured ?? `${request.protocol}://${request.headers.host}`;
      if ((origin !== undefined && origin !== expected) || (mode === 'server' && !origin)) {
        throw failure(403, 'ORIGIN_FORBIDDEN');
      }
      if (mode === 'server' && path !== '/api/v1/session/login') {
        if (!current || request.headers['x-csrf-token'] !== current.csrf || cookie.hp_csrf !== current.csrf) {
          throw failure(403, 'CSRF_INVALID');
        }
      }
    }
    if (current && path === '/api/v1/session/activity') current.activeAt = now;
  });

  const describe = (current?: Session) => {
    const security = options.securitySettings?.();
    return {
      sessionId: current?.publicId ?? '',
      mode,
      authenticated: Boolean(current),
      locked: Boolean(current?.locked),
      hasPin: Boolean(security?.appLockPinHash),
      hasInstanceCredential: Boolean(credential || account),
      hasAccount: Boolean(account),
      username: current && !current.locked ? account?.username : undefined,
      csrfToken: current?.csrf,
    };
  };

  app.post('/api/v1/session/activity', async (request) => {
    const body = request.body as { tabId?: unknown; visible?: unknown } | undefined;
    const current = attached.get(request);
    const security = options.securitySettings?.();
    if (current && body?.tabId !== undefined) {
      if (typeof body.tabId !== 'string' || body.tabId.length > 128 || typeof body.visible !== 'boolean') {
        throw failure(400, 'BAD_REQUEST');
      }
      const now = Date.now();
      current.tabs.set(body.tabId, { visible: body.visible, at: now });
      for (const [id, tab] of current.tabs) if (now - tab.at > 60_000) current.tabs.delete(id);
      if ([...current.tabs.values()].some((tab) => tab.visible)) current.hiddenAt = undefined;
      else current.hiddenAt ??= now;
      if (canLock(security) && current.hiddenAt !== undefined && (security?.appLockTimeoutMs ?? 0) === 0) {
        current.locked = true;
      }
    }
    return { active: true, locked: Boolean(current?.locked), requestId: request.id };
  });

  app.get('/api/v1/session', async (request) => ({ ...describe(attached.get(request)), requestId: request.id }));

  app.post('/api/v1/session/login', async (request, reply) => {
    const body = request.body as { username?: unknown; token?: unknown } | undefined;
    const security = options.securitySettings?.();
    if (mode === 'server' || canLock(security)) {
      const supplied = typeof body?.token === 'string' ? body.token : '';
      // A PIN unlocks an existing session, never a new server login.
      if (!verifyCredential(supplied, mode === 'local' ? security : undefined) || (account && body?.username !== account.username)) throw failure(401, 'AUTH');
    }
    const previous = attached.get(request);
    if (previous && previous.locked) {
      previous.locked = false;
      previous.hiddenAt = undefined;
      previous.activeAt = Date.now();
      return { ...describe(previous), requestId: request.id };
    }
    if (previous) drop(previous.id);
    const current = create(reply, false);
    return { ...describe(current), requestId: request.id };
  });

  app.post('/api/v1/session/unlock', async (request, reply) => {
    const body = request.body as { token?: unknown; pin?: unknown } | undefined;
    const supplied = typeof body?.pin === 'string' ? body.pin : typeof body?.token === 'string' ? body.token : '';
    const security = options.securitySettings?.();
    if (!verifyCredential(supplied, security)) throw failure(401, 'AUTH');
    let current = attached.get(request);
    if (!current) {
      current = create(reply, false);
    } else {
      current.locked = false;
      current.hiddenAt = undefined;
      current.activeAt = Date.now();
    }
    return { ...describe(current), requestId: request.id };
  });

  app.post('/api/v1/session/lock', async (request) => {
    const current = attached.get(request);
    const security = options.securitySettings?.();
    if (current && canLock(security)) {
      current.locked = true;
    }
    return { ...describe(current), requestId: request.id };
  });

  app.post('/api/v1/session/app-lock-pin', async (request) => {
    const current = attached.get(request);
    if (!current || current.locked) throw failure(401, 'AUTH');
    const body = request.body as { pin?: unknown; currentPin?: unknown } | undefined;
    const security = options.securitySettings?.();
    if (security?.appLockPinHash) {
      const suppliedCurrent = typeof body?.currentPin === 'string' ? body.currentPin : '';
      if (!verifyCredential(suppliedCurrent, security)) throw failure(401, 'AUTH');
    }
    if (body?.pin === null || body?.pin === '') {
      options.saveAppLockPinHash?.(null);
      return { configured: false, requestId: request.id };
    }
    if (typeof body?.pin !== 'string' || body.pin.trim().length < 4 || body.pin.length > 64) {
      throw failure(400, 'BAD_REQUEST');
    }
    options.saveAppLockPinHash?.(hashAppLockPin(body.pin.trim()));
    return { configured: true, requestId: request.id };
  });

  // 管理操作仅接受实例密码，独立 PIN 只用于解锁。
  function authorizeChange(request: FastifyRequest, password: unknown) {
    const current = attached.get(request);
    if (!current || current.locked || !sessions.has(current.id)) throw failure(401, 'AUTH');
    if (mode === 'server' && (typeof password !== 'string' || !verifyCredential(password))) {
      throw failure(403, 'INVALID_PASSWORD');
    }
    if (mode === 'local' && request.headers.origin !== (configured ?? `${request.protocol}://${request.headers.host}`)) {
      throw failure(403, 'ORIGIN_FORBIDDEN');
    }
  }

  if (mode === 'server' && options.saveAccount) {
    app.post('/api/v1/session/account', async (request, reply) => {
      const body = request.body as { currentPassword?: unknown; username?: unknown; password?: unknown } | undefined;
      authorizeChange(request, body?.currentPassword);
      const username = typeof body?.username === 'string' ? body.username.trim() : '';
      const password = body?.password;
      if (!username || username.length > 64 || /[\x00-\x1f\x7f]/.test(username) ||
          typeof password !== 'string' || password.trim().length < 12 || password.length > 256 ||
          /[\r\n]/.test(password)) throw failure(400, 'BAD_REQUEST');
      const next = { username, passwordHash: hashAppLockPin(password) };
      options.saveAccount!(next);
      account = next;
      for (const id of sessions.keys()) drop(id);
      setCookies(reply);
      return { updated: true };
    });
  }

  app.post('/api/v1/session/logout', async (request, reply) => {
    const current = attached.get(request);
    if (current) drop(current.id);
    setCookies(reply);
    return { ...describe(), requestId: request.id };
  });

  return {
    authorizeChange,
    id: (request: FastifyRequest) => attached.get(request)?.id ?? '',
    valid: (request: FastifyRequest) => {
      const value = attached.get(request);
      const security = options.securitySettings?.();
      if (!value || !sessions.has(value.id)) return false;
      if (value.expiresAt <= Date.now()) {
        drop(value.id);
        return false;
      }
      if (
        canLock(security) &&
        value.hiddenAt !== undefined &&
        Date.now() - value.hiddenAt >= (security?.appLockTimeoutMs ?? 0)
      ) {
        value.locked = true;
      }
      return !value.locked;
    },
    mode,
  };
}
