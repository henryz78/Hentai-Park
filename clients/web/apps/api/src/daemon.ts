import {spawn} from 'node:child_process';
import {randomBytes} from 'node:crypto';
import {createInterface} from 'node:readline';
import {request as httpRequest, type IncomingMessage} from 'node:http';
import {fileURLToPath} from 'node:url';
import type {FastifyReply, FastifyRequest} from 'fastify';

export type DictionaryTerm = {namespace: string; name: string; translation: string};

function unavailable() {
    return Object.assign(new Error('Rust service unavailable'), {
        code: 'STORAGE', statusCode: 503, publicError: true, retryable: true, causeCategory: 'storage',
    });
}

export class WebDaemon {
    private origin?: string;
    private credential = randomBytes(32).toString('base64url');
    private child?: ReturnType<typeof spawn>;
    private closed?: Promise<void>;

    async start(root: string, database: string, downloads: string) {
        const name = process.platform === 'win32' ? 'park-daemon.exe' : 'park-daemon';
        const child = spawn(fileURLToPath(new URL(name, import.meta.url)), ['--stdio'], {
            env: {...process.env, DATA_DIR: root, WEB_DB_PATH: database, DOWNLOAD_DIR: downloads,
                PORT: '0', AUTH_TOKEN: this.credential},
            stdio: ['pipe','pipe','inherit'], windowsHide: true,
        });
        this.child = child;
        this.closed = new Promise(resolve => child.once('close', () => {this.origin = undefined; resolve();}));
        const lines = createInterface({input: child.stdout});
        try {
            const port = await new Promise<number>((resolve,reject) => {
                const fail = () => reject(unavailable());
                child.once('error',fail);
                lines.once('close',fail);
                lines.once('line',line => {
                    const port = Number(line);
                    if (!/^\d+$/.test(line) || port < 1 || port > 65535) fail();
                    else resolve(port);
                });
            });
            this.origin = 'http://127.0.0.1:' + port;
        } catch(error) {
            await this.close();
            throw error;
        } finally {
            lines.close();
        }
    }

    async close() {
        const child = this.child;
        if (!child) return;
        this.origin = undefined;
        child.stdin?.end();
        const timeout = setTimeout(() => child.kill('SIGKILL'), 5000);
        try { await this.closed; }
        finally { clearTimeout(timeout); this.child = undefined; }
    }

    async dictionary(keyword: string, sources: string[], single: boolean, signal?: AbortSignal): Promise<DictionaryTerm[]> {
    if (!sources.length || !this.origin) return [];
    const target = this.origin + '/api/v1/tags/suggestions';
    signal?.throwIfAborted();
    const response = await new Promise<IncomingMessage>((resolve, reject) => {
      const req = httpRequest(target, {
        method: 'POST', signal,
        headers: {authorization: 'Bearer ' + this.credential, 'content-type': 'application/json'},
      }, resolve);
      req.once('error', reject);
      req.end(JSON.stringify({keyword, sources, single}));
    });
    if (response.statusCode !== 200) {
      response.resume();
      throw unavailable();
    }
    const chunks: Buffer[] = [];
    for await (const part of response) chunks.push(part);
    signal?.throwIfAborted();
    return JSON.parse(Buffer.concat(chunks).toString('utf8')) as DictionaryTerm[];
  }

  async forward(request: FastifyRequest, reply: FastifyReply, path: string, body?: object) {
        if (!this.origin) throw unavailable();
        const headers: Record<string,string> = {authorization: 'Bearer ' + this.credential};
        if (request.headers.range) headers.range = request.headers.range;
        if (body) headers['content-type'] = 'application/json';
        const controller = new AbortController();
        const stop = () => controller.abort();
        reply.raw.once('close',stop);
        try {
            const target = this.origin + '/api/v1/' + path;
            const result = await new Promise<IncomingMessage>((resolve,reject) => {
                const upstream = httpRequest(target, {
                    method: body ? 'POST' : request.method, headers, signal: controller.signal,
                }, resolve);
                upstream.once('error',reject);
                upstream.end(body ? JSON.stringify(body) : undefined);
            });
            reply.code(result.statusCode ?? 503);
            for (const name of ['content-length','content-type','accept-ranges','content-range','cache-control']) {
                const value = result.headers[name];
                if (value !== undefined) reply.header(name,value);
            }
            result.once('close',() => reply.raw.off('close',stop));
            return reply.send(result);
        } catch {
            reply.raw.off('close',stop);
            throw unavailable();
        }
    }
}
