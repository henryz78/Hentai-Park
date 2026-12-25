// 用 HTTP/2 直接读取网页和图片，让能放行普通请求的站点不必启动浏览器。
import http2 from 'node:http2';
import tls from 'node:tls';
import { brotliDecompressSync, gunzipSync, inflateSync } from 'node:zlib';
import { HostError, type NetworkRequest } from './network-primitives.js';
import { connectPinnedTunnel } from './proxy.js';

/** 站点不接受时还要留时间开浏览器，所以比普通请求的时限短。 */
const TIMEOUT_MS = 10000;

/** 按响应头解压，去掉解压后不再成立的头。解压后的大小同样受限。 */
export function decodedResponse(status: number, headers: Headers, chunks: Buffer[], method: string, maxBytes: number): Response {
  let body: Buffer<ArrayBufferLike> = Buffer.concat(chunks);
  // HEAD 和 304 会带压缩头但没有正文。
  const encoding = body.length ? headers.get('content-encoding')?.toLowerCase() : undefined;
  const options = { maxOutputLength: maxBytes };
  if (encoding === 'gzip' || encoding === 'x-gzip') body = gunzipSync(body, options);
  else if (encoding === 'deflate') body = inflateSync(body, options);
  else if (encoding === 'br') body = brotliDecompressSync(body, options);
  if (encoding) {
    headers.delete('content-encoding');
    headers.delete('content-length');
  }
  return new Response(method === 'HEAD' || [204, 205, 304].includes(status) ? null : new Uint8Array(body), { status, headers });
}

/**
 * 只发一次请求，不重试也不跟随重定向，目标地址须已通过 validateNetworkUrl。
 * shortcut: 每次新建连接，需要连续读取大量图片时再复用。
 */
export async function pinnedHttp2Request(
  target: URL,
  req: Pick<NetworkRequest, 'method' | 'headers' | 'body' | 'signal'>,
  address: { address: string; family: number } | undefined,
  maxBytes: number,
): Promise<Response> {
  const limit = AbortSignal.timeout(TIMEOUT_MS);
  const signal = req.signal ? AbortSignal.any([req.signal, limit]) : limit;
  const method = req.method ?? 'GET';
  const socket = await connectPinnedTunnel(target, address, signal, TIMEOUT_MS);
  const secure = tls.connect({
    socket,
    servername: target.hostname,
    rejectUnauthorized: true,
    ALPNProtocols: ['h2'],
    minVersion: 'TLSv1.2',
  });
  const session = http2.connect(target.origin, { createConnection: () => secure, settings: { enablePush: false } });
  let cancel = () => {};
  try {
    return await new Promise<Response>((done, reject) => {
      cancel = () => reject(req.signal?.aborted ? req.signal.reason : new HostError('TIMEOUT', 'upstream timed out'));
      signal.addEventListener('abort', cancel, { once: true });
      if (signal.aborted) cancel();
      secure.on('error', reject);
      session.on('error', reject);
      const headers = Object.fromEntries(Object.entries(req.headers ?? {}).map(([name, value]) => [name.toLowerCase(), value]));
      delete headers['keep-alive'];
      const stream = session.request({
        // 顺序不能改：Cloudflare 会把 :path 排在最前的请求当成程序拦下。
        ':method': method,
        ':scheme': 'https',
        ':authority': target.host,
        ':path': target.pathname + target.search,
        accept: '*/*',
        'accept-language': 'en-US,en;q=0.9',
        'accept-encoding': 'gzip, deflate, br',
        ...headers,
      }, { endStream: req.body === undefined });
      if (req.body !== undefined) stream.end(req.body);
      const received = new Headers();
      const chunks: Buffer[] = [];
      let status = 0;
      let bytes = 0;
      stream.on('response', (fields) => {
        status = Number(fields[':status']);
        for (const [name, value] of Object.entries(fields)) {
          if (name.startsWith(':') || value === undefined) continue;
          for (const item of Array.isArray(value) ? value : [value]) received.append(name, String(item));
        }
      });
      stream.on('data', (chunk: Buffer) => {
        bytes += chunk.length;
        if (bytes > maxBytes) reject(new HostError('PARSE', 'upstream response exceeds limit'));
        else chunks.push(chunk);
      });
      stream.on('error', reject);
      // 断线时也会触发 end，要等流关闭后看结束码，才能确定内容已收完。
      stream.on('close', () => {
        if (!status || stream.rstCode !== http2.constants.NGHTTP2_NO_ERROR) {
          reject(new HostError('NETWORK', 'upstream closed the connection'));
          return;
        }
        try {
          done(decodedResponse(status, received, chunks, method, maxBytes));
        } catch (error) {
          reject(error);
        }
      });
    });
  } finally {
    signal.removeEventListener('abort', cancel);
    session.destroy();
    secure.destroy();
  }
}
