import { createHash } from 'node:crypto';
import { unwrapHlsResource } from '@hentai-park/source-host';
import { aborted, permanent, retryable, runtimeText } from './task-errors.js';
import type { DownloadEntry, DownloadContext, SourceHostInvoker } from './download-types.js';

export async function limitedBody(response: Response, max: number, signal?: AbortSignal,onChunk?:(size:number)=>void) {
    if (!response.ok || !response.body)
        throw retryable('MEDIA_FETCH_FAILED');
    const expected = response.headers.get('content-length');
    if (expected !== null && (!/^\d+$/.test(expected) || Number(expected) > max)) {
        await response.body.cancel();
        throw permanent('MEDIA_TOO_LARGE');
    }
    const parts: Uint8Array[] = [];
    let size = 0;
    const reader = response.body.getReader();
    const cancelRead = () => { void reader.cancel().catch(() => undefined); };
    signal?.addEventListener('abort', cancelRead, { once: true });
    try {
        while (true) {
            aborted(signal);
            const item = await reader.read();
            if (item.done)
                break;
            size += item.value.length;
            if (size > max)
                throw permanent('MEDIA_TOO_LARGE');
            onChunk?.(item.value.length);
            parts.push(item.value);
        }
    }
    finally {
        signal?.removeEventListener('abort', cancelRead);
        await reader.cancel().catch(() => undefined);
    }
    if (!size)
        throw permanent('MEDIA_EMPTY');
    if (expected !== null && Number(expected) !== size)
        throw retryable('MEDIA_TRUNCATED');
    return Buffer.concat(parts);
}
export async function hlsEntries(host: SourceHostInvoker, url: string, context: DownloadContext, quality?: number,mediaContext?:string,inline?:{manifest:string;keys:Record<string,string>},live=false,offset=0): Promise<DownloadEntry[]> {
    if(inline&&(typeof inline.manifest!=='string'||Buffer.byteLength(inline.manifest)>2*1024*1024||!inline.keys||typeof inline.keys!=='object'||Object.keys(inline.keys).length>32||Object.values(inline.keys).some(value=>typeof value!=='string'||Buffer.from(value,'base64').length!==16)))throw permanent('SOURCE_PROTOCOL_ERROR');
    const options = { signal: context.signal,mediaContext };
    let response = inline?new Response(inline.manifest):await host.fetchResource!(url, options);
    if (response.url) url = response.url;
    let text = new TextDecoder().decode(unwrapHlsResource(await limitedBody(response, 2 * 1024 * 1024, context.signal),2*1024*1024));
    let codec:string|undefined;
    if (!text.startsWith('#EXTM3U'))
        throw permanent('SOURCE_PROTOCOL_ERROR');
    if (text.includes('#EXT-X-STREAM-INF:')) {
        const lines = text.split(/\r?\n/).map(line => line.trim());
        const audioTracks = new Map<string, string>();
        for (const line of lines) {
            if (!line.startsWith('#EXT-X-MEDIA:') || !/TYPE=AUDIO\b/.test(line)) continue;
            const groupId = /GROUP-ID="([^"]+)"/.exec(line)?.[1];
            const uri = /URI="([^"]+)"/.exec(line)?.[1];
            if (groupId && uri && (!audioTracks.has(groupId) || /DEFAULT=YES\b/.test(line))) {
                audioTracks.set(groupId, new URL(uri, url).href);
            }
        }
        const choices: Array<{
            url: string;
            quality: number;
            bandwidth: number;
            codec?:string;
            audioGroup?:string;
            rawInf:string;
        }> = [];
        for (let i = 0; i < lines.length; i++) {
            const line = lines[i]!;
            if (!line.startsWith('#EXT-X-STREAM-INF:'))
                continue;
            const next = lines[i + 1];
            if (!next || next.startsWith('#'))
                throw permanent('SOURCE_PROTOCOL_ERROR');
            choices.push({ url: new URL(next, url).href, quality: Number(/RESOLUTION=\d+x(\d+)/.exec(line)?.[1] ?? 0), bandwidth: Number(/BANDWIDTH=(\d+)/.exec(line)?.[1] ?? 0),codec:/CODECS="([^"]+)"/.exec(line)?.[1],audioGroup:/AUDIO="([^"]+)"/.exec(line)?.[1],rawInf:line });
        }
        choices.sort((a, b) => b.quality - a.quality || b.bandwidth - a.bandwidth);
        const selected = quality ? choices.find(item => item.quality <= quality) ?? choices[0] : choices[0];
        if (!selected)
            throw permanent('SOURCE_PROTOCOL_ERROR');
        const separateAudioUrl = selected.audioGroup ? audioTracks.get(selected.audioGroup) : undefined;
        if (separateAudioUrl) {
            if (live) throw permanent('UNSUPPORTED_HLS_AUDIO_DOWNLOAD');
            const videoEntries = await hlsEntries(host, selected.url, context, undefined, mediaContext, inline, false, offset);
            const videoManifestIndex = offset + videoEntries.length - 1;
            videoEntries[videoEntries.length - 1]!.kind = 'child-manifest';
            const audioOffset = offset + videoEntries.length;
            const audioEntries = await hlsEntries(host, separateAudioUrl, context, undefined, mediaContext, inline, false, audioOffset);
            const audioManifestIndex = audioOffset + audioEntries.length - 1;
            audioEntries[audioEntries.length - 1]!.kind = 'child-manifest';
            const videoName = `${String(videoManifestIndex).padStart(6, '0')}.m3u8`;
            const audioName = `${String(audioManifestIndex).padStart(6, '0')}.m3u8`;
            const masterLines = [
                '#EXTM3U',
                '#EXT-X-VERSION:4',
                `#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Audio",DEFAULT=YES,AUTOSELECT=YES,URI="${audioName}"`,
                selected.rawInf.replace(/AUDIO="[^"]+"/, 'AUDIO="audio"'),
                videoName,
            ];
            return [...videoEntries, ...audioEntries, { url: '', kind: 'manifest', data: new TextEncoder().encode(masterLines.join('\n')) }];
        }
        url = selected.url;
        codec=selected.codec===undefined?undefined:runtimeText(selected.codec,'codec',512);
        response = await host.fetchResource!(url, options);
        if (response.url) url = response.url;
        text = new TextDecoder().decode(unwrapHlsResource(await limitedBody(response, 2 * 1024 * 1024, context.signal),2*1024*1024));
    }
    if (!text.startsWith('#EXTM3U') || !live&&!text.includes('#EXT-X-ENDLIST') || /#EXT-X-(?:STREAM-INF|MEDIA:|BYTERANGE|GAP|PART|PRELOAD-HINT)/.test(text))
        throw permanent('UNSUPPORTED_HLS');
    const entries: DownloadEntry[] = [];
    const output: string[] = [];
    let key: Uint8Array | undefined;
    let iv: Uint8Array | undefined;
    let sequence = 0;
    let mapSeen = false;
    let duration=0,discontinuity=false,initialization:string|undefined;
    for (const raw of text.split(/\r?\n/)) {
        context.assertLease();
        aborted(context.signal);
        const line = raw.trim();
        if(line.startsWith('#EXTINF:')){duration=Number(line.slice(8).split(',')[0]);if(!Number.isFinite(duration)||duration<=0||duration>600)throw permanent('SOURCE_PROTOCOL_ERROR');}
        if(line==='#EXT-X-DISCONTINUITY')discontinuity=true;
        if (line.startsWith('#EXT-X-MEDIA-SEQUENCE:')) {
            sequence = Number(line.slice(line.indexOf(':') + 1));
            if (!Number.isSafeInteger(sequence) || sequence < 0)
                throw permanent('SOURCE_PROTOCOL_ERROR');
        }
        if (line.startsWith('#EXT-X-KEY:')) {
            const method = /METHOD=([^,]+)/.exec(line)?.[1];
            if (method === 'NONE') {
                key = undefined;
                iv = undefined;
                continue;
            }
            if (method !== 'AES-128' || /KEYFORMAT=/.test(line) && !/KEYFORMAT="identity"/.test(line))
                throw permanent('UNSUPPORTED_HLS');
            const keyUrl = /URI="([^"]+)"/.exec(line)?.[1];
            if (!keyUrl)
                throw permanent('SOURCE_PROTOCOL_ERROR');
            const keyAddress=new URL(keyUrl,url).href;
            key = inline?.keys[keyAddress]?Buffer.from(inline.keys[keyAddress],'base64'):await limitedBody(await host.fetchResource!(keyAddress, options), 16, context.signal);
            if (key.length !== 16)
                throw permanent('HLS_KEY_INVALID');
            const encoded = /IV=0x([a-fA-F0-9]+)/.exec(line)?.[1];
            if (encoded && encoded.length > 32)
                throw permanent('HLS_IV_INVALID');
            iv = encoded ? Buffer.from(encoded.padStart(32, '0'), 'hex') : undefined;
            continue;
        }
        const map = line.startsWith('#EXT-X-MAP:') ? /URI="([^"]+)"/.exec(line)?.[1] : undefined;
        if (line.startsWith('#EXT-X-MAP:') && (!map || !live&&(mapSeen || entries.length) || /BYTERANGE=/.test(line)))
            throw permanent('UNSUPPORTED_HLS');
        if (map || line && !line.startsWith('#')) {
            if (entries.length >= 20000)
                throw permanent('HLS_LIMIT');
            if (map)
                mapSeen = true;
            const sequenceIv = Buffer.alloc(16);
            sequenceIv.writeBigUInt64BE(BigInt(sequence), 8);
            if (map && key && !iv)
                throw permanent('HLS_IV_INVALID');
            const name = `${String(offset+entries.length).padStart(6, '0')}.bin`;
            if(live&&!map&&!duration)throw permanent('SOURCE_PROTOCOL_ERROR');
            if(map)initialization=createHash('sha256').update(JSON.stringify([new URL(map,url).href,key?Buffer.from(key).toString('hex'):null,iv?Buffer.from(iv).toString('hex'):null])).digest('hex');
            entries.push({ url: new URL(map ?? line, url).href, kind: 'segment',mediaContext,...(live?{recording:{sequence,duration:map?0:duration,discontinuity,map:!!map,initialization,codec}}:{}), ...(key ? { key, iv: iv ?? sequenceIv } : {}) });
            if(!map){duration=0;discontinuity=false;}
            output.push(map ? `#EXT-X-MAP:URI="${name}"` : name);
            if (!map)
                sequence++;
            continue;
        }
        if (line.startsWith('#EXT-X-') && /URI=/.test(line))
            throw permanent('UNSUPPORTED_HLS');
        if (!line.startsWith('#EXT-X-TOKEN'))
            output.push(line);
    }
    if (!entries.length)
        throw permanent('SOURCE_PROTOCOL_ERROR');
    entries.push({ url: '', kind: 'manifest', data: new TextEncoder().encode(output.join('\n')) });
    return entries;
}
