import type { FastifyInstance, FastifyRequest } from 'fastify';
import type { DatabaseSync } from 'node:sqlite';
import { configureDoh, configureFakeIpAllowed, configureHttpProxy, parseHttpProxy, validateDoh,
  isLanAddress, isPrivateAddress } from '@hentai-park/source-host';
import { isIP } from 'node:net';
import { volumeKey } from './data-key.js';

function invalid(code: string, statusCode = 400) {
  return Object.assign(new Error(code), {code, statusCode, publicError: true, causeCategory: 'validation'});
}

export type AiPolicy = { allowLoopback: boolean; lanOrigins: string[] };
type Network = AiPolicy & {
  proxy: string;
  allowLocalProxy: boolean;
  doh: string;
  fakeIp: boolean;
  version: number;
};

function lanOrigin(input: unknown) {
  if (typeof input !== 'string' || input.length > 512 ||
      !/^https?:\/\/(?:\[[a-f\d:]+\]|[a-z\d_.-]+)(?::\d+)?\/?$/i.test(input)) throw Error();
  const url = new URL(input);
  const host = url.hostname.replace(/^\[|\]$/g, '');
  if (url.port === '0' || host === 'localhost' || (isIP(host) && !isLanAddress(host))) throw Error();
  return url.origin;
}

function present(value: Network) {
  const proxy = value.proxy ? parseHttpProxy(value.proxy) : undefined;
  return { ...value, proxy: proxy?.origin ?? '', hasProxyAuth: Boolean(proxy?.username || proxy?.password) };
}

function parse(body: Record<string, unknown>, previous: Network): Network {
  const { allowLocalProxy, fakeIp, allowLoopback, lanOrigins } = body;
  if (typeof body.proxy !== 'string' || typeof body.doh !== 'string' ||
      typeof allowLocalProxy !== 'boolean' || typeof fakeIp !== 'boolean' || typeof allowLoopback !== 'boolean' ||
      !Array.isArray(lanOrigins) || lanOrigins.length > 64) throw invalid('BAD_REQUEST', 400);
  let proxy = body.proxy.trim();
  const doh = body.doh.trim();
  try {
    if (proxy) {
      if (proxy.length > 8192 || /[\\?#\s]/.test(proxy)) throw Error();
      const url = parseHttpProxy(proxy);
      const host = url.hostname.replace(/^\[|\]$/g, '');
      if (!allowLocalProxy && (host === 'localhost' || (isIP(host) && isPrivateAddress(host, false)))) throw Error();
      // Only retain credentials on the same proxy, never when changing host, port or protocol.
      if (!url.username && !url.password && body.clearProxyAuth !== true && url.origin === present(previous).proxy) {
        proxy = previous.proxy;
      } else proxy = url.href;
    }
  } catch { throw invalid('INVALID_PROXY', 400); }
  try { if (doh) validateDoh(doh); } catch { throw invalid('INVALID_DOH', 400); }
  let origins: string[];
  try { origins = [...new Set(lanOrigins.map(lanOrigin))]; } catch { throw invalid('INVALID_AI_ORIGIN', 400); }
  return { proxy, allowLocalProxy, doh, fakeIp, allowLoopback, lanOrigins: origins, version: previous.version + 1 };
}

function apply(value: Network) {
  configureHttpProxy(value.proxy, { allowLocal: value.allowLocalProxy });
  configureFakeIpAllowed(value.fakeIp);
  configureDoh(value.doh);
}

export function installInstanceNetwork(app: FastifyInstance, db: DatabaseSync, sessions: {
  mode: 'server' | 'local';
  authorizeChange(request: FastifyRequest, password: unknown): void;
}, onChange?: () => void) {
  const local = sessions.mode === 'local';
  const env = process.env;
  const stored = db.prepare("SELECT value_json FROM app_settings WHERE key='__instanceNetwork'").get();
  // Existing deployments keep their defaults until the instance has its own configuration.
  let current: Network = stored
    ? JSON.parse(volumeKey(db).open('instance-network', JSON.parse(String(stored.value_json))))
    : {
      version: 0,
      proxy: env.WEB_HTTP_PROXY ?? (local ? env.HTTPS_PROXY ?? env.HTTP_PROXY ?? env.https_proxy ?? env.http_proxy : undefined) ?? '',
      allowLocalProxy: local || env.WEB_HTTP_PROXY_ALLOW_LOCAL === 'true',
      doh: env.WEB_DOH_URL?.trim() ?? '',
      fakeIp: local || env.WEB_ALLOW_FAKE_IP === 'true',
      allowLoopback: local || env.WEB_ALLOW_LOCAL_AI === 'true',
      lanOrigins: [],
    };
  function persist(value: Network) {
    const sealed = volumeKey(db).seal('instance-network', JSON.stringify(value));
    db.prepare("INSERT OR REPLACE INTO app_settings(key,value_json,updated_at) VALUES('__instanceNetwork',?,?)")
      .run(JSON.stringify(sealed), new Date().toISOString());
  }
  apply(current);
  if (!stored && [env.WEB_HTTP_PROXY, env.WEB_DOH_URL, env.WEB_HTTP_PROXY_ALLOW_LOCAL, env.WEB_ALLOW_FAKE_IP,
      env.WEB_ALLOW_LOCAL_AI].some(value => value && value !== 'false')) persist(current);

  app.get('/api/v1/instance/network', async (_, reply) => {
    reply.header('cache-control', 'no-store');
    return present(current);
  });
  app.put('/api/v1/instance/network', async request => {
    const body = request.body as Record<string, unknown>;
    sessions.authorizeChange(request, body?.currentPassword);
    if (body?.version !== current.version) throw invalid('CONFLICT', 409);
    const next = parse(body, current);
    persist(next);
    apply(next);
    current = next;
    onChange?.();
    return present(current);
  });
  return (): AiPolicy => ({ allowLoopback: current.allowLoopback, lanOrigins: current.lanOrigins });
}
