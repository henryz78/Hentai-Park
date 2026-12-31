import { createHash } from 'node:crypto';
import { closeSync, createWriteStream, fstatSync, openSync, readFileSync, realpathSync, statSync } from 'node:fs';
import { isAbsolute, relative } from 'node:path';
import { pipeline } from 'node:stream/promises';
import { parentPort, workerData } from 'node:worker_threads';
import { buildComicInfoXml, comicPdfChunks, imageExtension } from './comic-transfer.js';
import { archiveChunks, type ArchiveEntry } from './raw-zip.js';
import type { ComicExportJob, ExportPage } from './comic-export.js';

const job = workerData as ComicExportJob;
const changed = () => Object.assign(new Error(), { code: 'OFFLINE_FILE_CHANGED', statusCode: 409, publicError: true });

function readImage(page: ExportPage) {
  const actual = realpathSync.native(page.path);
  const path = relative(job.root, actual);
  if (path.startsWith('..') || isAbsolute(path))
    throw Object.assign(new Error(), { code: 'BLOCKED', statusCode: 403, publicError: true });
  const before = statSync(actual);
  if (!before.isFile() || before.size !== page.size) throw changed();
  const fd = openSync(actual, 'r');
  try {
    const stat = fstatSync(fd);
    if (!stat.isFile() || stat.dev !== before.dev || stat.ino !== before.ino || stat.size !== page.size) throw changed();
    const image = readFileSync(fd);
    if (image.length !== page.size || (page.sha256 && createHash('sha256').update(image).digest('hex') !== page.sha256))
      throw changed();
    return image;
  } finally { closeSync(fd); }
}

function* pdf(start: number, end: number) {
  function* images() {
    for (let i = start; i < end; i++) yield readImage(job.pages[i]!);
  }
  yield* comicPdfChunks(images(), end - start);
}

function* volumes(): Generator<ArchiveEntry> {
  let start = 0;
  for (const [index, end] of job.ends.entries()) {
    const first = start;
    yield { name: `${job.baseName}-${String(index + 1).padStart(3, '0')}.pdf`, chunks: () => pdf(first, end) };
    start = end;
  }
}

function* cbz(): Generator<ArchiveEntry> {
  const info = buildComicInfoXml({ ...job.meta, pageCount: job.pages.length });
  yield { name: 'ComicInfo.xml', size: info.length, chunks: () => [info] };
  for (const page of job.pages) {
    const image = readImage(page);
    yield { name: page.name + '.' + imageExtension(image), size: page.size, chunks: () => [image] };
  }
}

try {
  const chunks = job.format === 'cbz' ? archiveChunks(cbz()) :
    job.ends.length > 1 ? archiveChunks(volumes()) : pdf(0, job.pages.length);
  await pipeline(chunks, createWriteStream(job.output, { flags: 'wx', mode: 0o600 }));
  parentPort!.postMessage({ ok: true });
} catch (cause) {
  const error = cause as { code?: string; statusCode?: number; publicError?: boolean };
  let code = error.publicError ? error.code : undefined;
  let statusCode = error.publicError ? error.statusCode : undefined;
  if (['ENOSPC', 'EDQUOT', 'EACCES', 'EPERM', 'EROFS'].includes(error.code ?? '')) {
    code = 'EXPORT_STORAGE';
    statusCode = 507;
  }
  if (error.code === 'ENOENT') { code = 'NOT_FOUND'; statusCode = 404; }
  if (job.format === 'pdf' && code === 'BAD_REQUEST') { code = 'PDF_REQUIRES_CLIENT_TRANSCODE'; statusCode = 422; }
  parentPort!.postMessage({ ok: false, code: code ?? 'EXPORT_FAILED', statusCode: statusCode ?? 500 });
}
