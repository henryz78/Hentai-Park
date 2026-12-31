import { createReadStream } from 'node:fs';
import { mkdtemp, realpath, rm, stat } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import type { DatabaseSync } from 'node:sqlite';
import { Worker } from 'node:worker_threads';
import type { FastifyReply } from 'fastify';
import { pdfLimits, type ComicInfoMetadata } from './comic-transfer.js';

export interface ExportPage {
  name: string;
  path: string;
  size: number;
  sha256?: string;
}

export interface ComicExportJob {
  format: 'pdf' | 'cbz';
  root: string;
  output: string;
  meta: ComicInfoMetadata;
  pages: ExportPage[];
  baseName: string;
  ends: number[];
}

const fail = (code: string, statusCode: number) =>
  Object.assign(new Error(code), { code, statusCode, publicError: true, causeCategory: 'validation' });

export function pdfPreference(db: DatabaseSync): number {
  const row = db.prepare('SELECT value_json FROM app_settings WHERE key=?').get('pdfPagesPerFile');
  const value = row ? Number(JSON.parse(String(row.value_json))) : 300;
  return Number.isInteger(value) && value >= 0 && value <= 5000 ? value : 300;
}

// Keep older saved preferences valid. Positive values are upper bounds; zero
// explicitly requests a single file and must never silently produce a ZIP.
export function pdfPlan(pages: readonly ExportPage[], limit: number) {
  const ends: number[] = [];
  let start = 0, size = 0;
  for (const [index, page] of pages.entries()) {
    if (page.size > pdfLimits.bytes) throw fail('RESOURCE_LIMIT', 413);
    if (index - start >= Math.min(limit || pdfLimits.pages, pdfLimits.pages) || size + page.size > pdfLimits.bytes) {
      if (!limit) throw fail('PDF_VOLUME_LIMIT', 422);
      ends.push(index);
      start = index;
      size = 0;
    }
    size += page.size;
  }
  ends.push(pages.length);
  return ends;
}

async function generate(job: ComicExportJob, signal?: AbortSignal) {
  signal?.throwIfAborted();
  const worker = new Worker(new URL('./comic-export-worker.js', import.meta.url), { workerData: job });
  const cancel = () => { void worker.terminate(); };
  signal?.addEventListener('abort', cancel, { once: true });
  try {
    await new Promise<void>((resolve, reject) => {
      worker.once('message', result => {
        if (result.ok) resolve();
        else reject(fail(result.code, result.statusCode));
      });
      worker.once('error', reject);
      worker.once('exit', () => reject(signal?.aborted ? fail('CANCELLED', 499) : fail('EXPORT_FAILED', 500)));
    });
  } finally {
    signal?.removeEventListener('abort', cancel);
    await worker.terminate();
  }
}

export function comicExporter(downloadDir: string, attachmentName: (name: string) => string) {
  let active = 0;
  return async function send(reply: FastifyReply, signal: AbortSignal | undefined,
    input: Omit<ComicExportJob, 'output' | 'root' | 'ends'>, limit: number, preview = false) {
    const { format, pages, baseName } = input;
    if (!pages.length) throw fail('UNSUPPORTED', 422);
    const bytes = pages.reduce((total, page) => total + page.size, 0);
    if (bytes > 512 * 1024 * 1024) throw fail('RESOURCE_LIMIT', 413);
    if (preview) {
      const volumes = pdfPlan(pages, pdfLimits.pages).length;
      return reply.header('cache-control', 'private, no-store').send({
        pages: pages.length, bytes, maxPages: pdfLimits.pages, maxVolumeBytes: pdfLimits.bytes,
        defaultPages: Math.min(limit, pdfLimits.pages), needsSplit: volumes > 1,
      });
    }
    const ends = format === 'pdf' ? pdfPlan(pages, limit) : [];
    if (active >= 2) throw fail('RATE_LIMITED', 429);
    active++;
    let dir: string | undefined;
    const cleanup = async () => {
      try {
        if (dir) await rm(dir, { recursive: true, force: true, maxRetries: 3 });
      } finally { active--; }
    };
    let streaming = false;
    try {
      const root = await realpath(downloadDir);
      dir = await mkdtemp(join(tmpdir(), 'park-comic-'));
      const output = join(dir, 'export');
      await generate({ ...input, root, output, ends }, signal);
      const { size } = await stat(output);
      signal?.throwIfAborted();
      const [type, suffix] = format === 'cbz' ? ['application/vnd.comicbook+zip', '.cbz'] as const
        : ends.length > 1 ? ['application/zip', '-pdf.zip'] as const : ['application/pdf', '.pdf'] as const;
      reply.type(type).header('content-disposition', attachmentName(baseName + suffix)).header('content-length', size);
      const stream = createReadStream(output);
      const stop = () => stream.destroy();
      stream.once('close', () => {
        signal?.removeEventListener('abort', stop);
        void cleanup().catch(() => reply.log.warn('comic export cleanup failed'));
      });
      signal?.addEventListener('abort', stop, { once: true });
      streaming = true;
      try { return reply.send(stream); } catch (error) { stream.destroy(); throw error; }
    } catch (error) {
      if (['ENOSPC', 'EDQUOT', 'EACCES', 'EPERM', 'EROFS'].includes((error as NodeJS.ErrnoException).code ?? ''))
        throw fail('EXPORT_STORAGE', 507);
      throw error;
    } finally {
      if (!streaming) await cleanup();
    }
  };
}
