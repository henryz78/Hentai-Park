import { createHash, createDecipheriv } from 'node:crypto';
import { open } from 'node:fs/promises';
import { decodeImage, unwrapHlsResource } from '@hentai-park/source-host';
import type { DownloadContext, DownloadEntry, SourceHostInvoker } from './download-types.js';
import { limitedBody } from './hls.js';
import { abortableDelay, aborted, classifySourceError, errorCode, permanent, retryable } from './task-errors.js';

interface FileTransfer {
    host: SourceHostInvoker;
    context: DownloadContext;
    entry: DownloadEntry;
    part: string;
    transferSignal: AbortSignal;
    receive: (size: number) => void;
    maxFileBytes?: number;
    recordingRemaining?: number;
}

// Write a fenced temporary file. The caller owns the atomic rename and database commit.
export async function writeDownloadPart({
    host, context, entry, part, transferSignal, receive, maxFileBytes, recordingRemaining,
}: FileTransfer) {
    let size = 0;
    const hash = createHash('sha256');
    let response = entry.data ? new Response(entry.data as BodyInit) : entry.attachment?await entry.attachment.read({signal:transferSignal}):await host.fetchResource!(entry.url, {signal:transferSignal,mediaContext:entry.mediaContext,image:entry.kind==='image'});
    if (entry.key) {
        const cipher = unwrapHlsResource(await limitedBody(response, 32 * 1024 * 1024, transferSignal,receive),32*1024*1024);
        const decipher = createDecipheriv('aes-128-cbc', entry.key, entry.iv!);
        response = new Response(Buffer.concat([decipher.update(cipher), decipher.final()]));
    }
    else if(entry.kind==='segment')response=new Response(unwrapHlsResource(await limitedBody(response,32*1024*1024,transferSignal,receive),32*1024*1024) as BodyInit);
    let wholeRange: number | undefined;
    if (response.status === 206 && (entry.kind === 'video' || entry.kind === 'audio')) {
        const range = /^bytes 0-(\d+)\/(\d+)$/.exec(response.headers.get('content-range') ?? '');
        const total = range ? Number(range[2]) : 0;
        if (range && Number.isSafeInteger(total) && total > 0 && Number(range[1]) === total-1 &&
            (response.headers.get('content-encoding') ?? 'identity').toLowerCase() === 'identity') wholeRange = total;
    }
    if ((response.status !== 200 && wholeRange === undefined) || !response.body) {
        await response.body?.cancel();
        throw response.status === 401 ? permanent('LOGIN_REQUIRED') : retryable(`MEDIA_HTTP_${response.status}`);
    }
    const type = response.headers.get('content-type')?.split(';')[0]?.toLowerCase() ?? '';
    if (!entry.data&&(type === 'text/html' || type === 'application/json' || entry.kind === 'image' && type && !type.startsWith('image/') && type !== 'application/octet-stream' && type !== 'binary/octet-stream')) {
        await response.body.cancel();
        throw permanent('MEDIA_CONTENT_TYPE');
    }
    const max = entry.kind === 'image' ? 20 * 1024 * 1024 : entry.kind === 'segment' ? 32 * 1024 * 1024 : maxFileBytes ?? 512 * 1024 * 1024;
    const expected = response.headers.get('content-length');
    if ((wholeRange !== undefined && wholeRange > max) || expected !== null && (!/^\d+$/.test(expected) || Number(expected) > max)) {
        await response.body.cancel();
        throw permanent('MEDIA_TOO_LARGE');
    }
    if (entry.kind === 'image' && response.headers.get('x-hp-image-decoded') !== '1') {
        const encoded = await limitedBody(response, 20 * 1024 * 1024, transferSignal,receive);
        let decoded: ReturnType<typeof decodeImage>;
        try {
            decoded = decodeImage(encoded, host.manifest!.imageDecrypt, entry.url || response.url);
        }
        catch (error) {
            throw classifySourceError(error);
        }
        response = new Response(decoded.bytes as BodyInit, { headers: { 'content-type': decoded.mime } });
    }
    if (!response.body)
        throw permanent('MEDIA_EMPTY');
    const file = await open(part, 'w');
    const reader = response.body.getReader();
    const cancelRead = () => { void reader.cancel().catch(() => undefined); };
    transferSignal.addEventListener('abort', cancelRead, { once: true });
    try {
        while (true) {
            aborted(context.signal);
            aborted(transferSignal);
            const chunk = await reader.read();
            if (chunk.done)
                break;
            size += chunk.value.length;
            if (recordingRemaining !== undefined && size > recordingRemaining)
                throw permanent(entry.kind === 'manifest' ? 'MEDIA_TOO_LARGE' : 'RECORDING_BUDGET');
            if (size > max) throw permanent('MEDIA_TOO_LARGE');
            if(!entry.data&&!entry.key&&entry.kind!=='image'&&entry.kind!=='segment')receive(chunk.value.length);
            hash.update(chunk.value);
            await file.writeFile(chunk.value);
        }
        await file.sync();
    }
    finally {
        transferSignal.removeEventListener('abort', cancelRead);
        await reader.cancel().catch(() => undefined);
        await file.close();
    }
    aborted(transferSignal);
    if (!size || (wholeRange !== undefined && size !== wholeRange) || entry.kind !== 'image' && expected !== null && Number(expected) !== size)
        throw retryable('MEDIA_TRUNCATED');
    return {size, digest: hash.digest('hex')};
}

const retryCodes = new Set(['NETWORK','ECONNRESET','ETIMEDOUT','EPIPE','TIMEOUT','MEDIA_TRUNCATED']);
export async function transferPlan(
    entries: DownloadEntry[], parallel: number, controller: AbortController, signal: AbortSignal,
    transfer: (index: number) => Promise<void>, reset: (index: number) => void,
) {
    let next = 0;
    let failure: unknown;
    async function run() {
        while (next < entries.length) {
            const index = next++;
            const entry = entries[index]!;
            for (let attempt = 0; ; attempt++) {
                try {
                    aborted(signal);
                    await transfer(index);
                    break;
                } catch (error) {
                    if (attempt >= 2 || signal.aborted || !entry.url || entry.attachment ||
                        !retryCodes.has(errorCode(error, 'UNKNOWN')) || (error as {retryable?: boolean})?.retryable === false)
                        throw error;
                    reset(index);
                    await abortableDelay(250 * (attempt + 1), signal);
                }
            }
        }
    }
    const tasks = Array.from({length: Math.min(parallel, entries.length)}, async () => {
        try {
            await run();
        } catch (error) {
            if (!controller.signal.aborted) failure = error;
            controller.abort(error);
            throw error;
        }
    });
    const failed = (await Promise.allSettled(tasks)).find(item => item.status === 'rejected');
    if (failed?.status === 'rejected') throw failure ?? failed.reason;
}
