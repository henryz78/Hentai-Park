import type { ContentId, DownloadContext, DownloadEntry, RecordingRequest, SourceHostInvoker } from './download-types.js';
import { hlsEntries } from './hls.js';
import { abortableDelay, aborted, errorCode, permanent, retryable, runtimeText } from './task-errors.js';

type SegmentInfo = NonNullable<DownloadEntry['recording']>;
const trailer = '#EXT-X-ENDLIST';

// Each committed segment already journals its duration, volume and boundaries in download_files.
// Keep the current volume in append order. Only rollover, recovery or stop materializes the VOD file.
export class RecordingVolume {
    private readonly rows: string[] = [];
    private target = 0;
    private hasMap = false;
    private rowBytes = 0;
    segments = 0;
    duration = 0;
    manifestIndex?: number;

    constructor(readonly number: number) {}

    private header() {
        return `#EXTM3U\n#EXT-X-VERSION:${this.hasMap ? 6 : 3}\n#EXT-X-TARGETDURATION:${this.target}\n` +
            '#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n';
    }

    get byteLength() {
        return this.header().length + this.rowBytes + trailer.length;
    }

    append(index: number, info: SegmentInfo) {
        const name = String(index).padStart(6, '0') + '.bin';
        let row = info.discontinuity ? '#EXT-X-DISCONTINUITY\n' : '';
        if (info.map) {
            this.hasMap = true;
            row += `#EXT-X-MAP:URI="${name}"\n`;
        } else {
            if (!Number.isFinite(info.duration) || info.duration <= 0) throw permanent('INVALID_RECORDING_CHECKPOINT');
            this.target = Math.max(this.target, Math.ceil(info.duration));
            this.segments++;
            this.duration += info.duration;
            row += `#EXTINF:${info.duration},\n${name}\n`;
        }
        this.rows.push(row);
        this.rowBytes += row.length; // All rows contain only ASCII.
    }

    rollback(info: SegmentInfo, target: number) {
        this.rowBytes -= this.rows.pop()!.length;
        if (info.map) this.hasMap = false;
        else {
            this.target = target;
            this.segments--;
            this.duration -= info.duration;
        }
    }

    get targetDuration() { return this.target; }

    manifest(): DownloadEntry {
        return {
            url: '', kind: 'manifest', format: 'hls',
            recording: {sequence: 0, duration: 0, volume: this.number},
            data: Buffer.from(this.header() + this.rows.join('') + trailer),
        };
    }
}

interface RecordingSession {
    context: DownloadContext;
    host: SourceHostInvoker;
    params: ContentId;
    entries: DownloadEntry[];
    transfer: (index: number, reserved?: number) => Promise<void>;
    recording: RecordingRequest;
    volumeLimit: number;
    stopped: () => boolean;
    savedBytes: () => number;
}

async function resolveLiveStream(host: SourceHostInvoker, params: ContentId, signal?: AbortSignal) {
    const candidates = await host.invoke('videos', params, {signal}) as Array<Record<string,unknown>>;
    if (!Array.isArray(candidates)) throw permanent('SOURCE_PROTOCOL_ERROR');
    const supported = candidates.filter(value => value?.format === 'hls');
    const selected = supported.find(value => value.preferred === true) ?? supported[0];
    if (!selected || selected.audio !== undefined) throw permanent('UNSUPPORTED_LIVE_RECORDING_FORMAT');
    return {
        url: runtimeText(selected.url, 'url', 16384),
        mediaContext: host.mediaContext?.(selected),
        hls: selected.hls as {manifest: string; keys: Record<string,string>} | undefined,
    };
}

export async function recordLive({
    context, host, params, entries, transfer, recording, volumeLimit, stopped, savedBytes,
}: RecordingSession) {
    if (!Number.isInteger(volumeLimit) || volumeLimit < 1 || volumeLimit > 20000)
        throw permanent('INVALID_RECORDING_LIMIT');

    async function seal(volume: RecordingVolume) {
        if (!volume.segments) return;
        const index = volume.manifestIndex ?? entries.length;
        entries[index] = volume.manifest();
        await transfer(index);
        delete entries[index]!.data;
    }

    // Old versions interleaved manifests with their segments. Keep file numbers stable, including
    // when a crash left the last manifest behind the last committed segment or missing entirely.
    const recovered = new Map<number, RecordingVolume>();
    let nextVolume = 0;
    for (const [index, entry] of entries.entries()) {
        const info = entry.recording!;
        const number = info.volume;
        if (number === undefined || !Number.isSafeInteger(number) || number < 0)
            throw permanent('INVALID_RECORDING_CHECKPOINT');
        const volume = recovered.get(number) ?? new RecordingVolume(number);
        recovered.set(number, volume);
        nextVolume = Math.max(nextVolume, number + 1);
        if (entry.kind === 'manifest') volume.manifestIndex = index;
        else if (entry.kind === 'segment') volume.append(index, info);
        else throw permanent('INVALID_RECORDING_CHECKPOINT');
    }
    let elapsed = 0;
    for (const volume of recovered.values()) {
        await seal(volume);
        elapsed += volume.duration;
    }
    recovered.clear();
    let current = new RecordingVolume(nextVolume);

    async function append(entry: DownloadEntry, info: SegmentInfo) {
        const index = entries.length;
        const target = current.targetDuration;
        current.append(index, info);
        entries.push({...entry, recording: info});
        try {
            await transfer(index, current.byteLength);
        } catch (error) {
            entries.pop();
            current.rollback(info, target);
            if (elapsed > 0 && errorCode(error, '') === 'RECORDING_BUDGET') return false;
            throw error;
        }
        entries[index] = {url: '', kind: 'segment', recording: info};
        return true;
    }

    let lastSequence: number | undefined;
    let previous: SegmentInfo | undefined;
    let boundary = false;
    let lastAdvance = performance.now();
    let deadline = lastAdvance + 60000 + Math.max(0, recording.durationSeconds - elapsed) * 1000;
    let stream: Awaited<ReturnType<typeof resolveLiveStream>> | undefined;

    read: while (elapsed < recording.durationSeconds && performance.now() < deadline &&
        !recording.stopRequested && !stopped() && savedBytes() < recording.maxBytes) {
        context.assertLease();
        aborted(context.signal);
        stream ??= await resolveLiveStream(host, params, context.signal);
        let fresh: DownloadEntry[];
        try {
            fresh = await hlsEntries(host, stream.url, context, undefined, stream.mediaContext, stream.hls, true);
        } catch (error) {
            aborted(context.signal);
            if (stopped()) break;
            stream = await resolveLiveStream(host, params, context.signal);
            fresh = await hlsEntries(host, stream.url, context, undefined, stream.mediaContext, stream.hls, true);
        }
        const segments = fresh.filter(entry => entry.recording && !entry.recording.map);
        if (!segments.length) throw permanent('SOURCE_PROTOCOL_ERROR');
        const latest = segments.at(-1)!.recording!;
        const reset = lastSequence !== undefined && latest.sequence < lastSequence;
        if (lastSequence === undefined || reset) {
            lastSequence = latest.sequence;
            lastAdvance = performance.now();
            if (reset) boundary = true;
        }
        for (const segment of segments) {
            const info = segment.recording!;
            if (info.sequence <= lastSequence) continue;
            if (stopped() || elapsed + info.duration > recording.durationSeconds || performance.now() >= deadline)
                break read;
            const split = info.discontinuity || boundary || info.sequence !== lastSequence + 1 ||
                previous?.initialization !== info.initialization || previous?.codec !== info.codec ||
                current.segments >= volumeLimit;
            if (split && current.segments) {
                await seal(current);
                current = new RecordingVolume(current.number + 1);
            }
            const needsMap = !current.segments && info.initialization;
            // Leave room for the closing manifest within canonicalDownloadPath's index range.
            if (entries.length + (needsMap ? 2 : 1) > 20000) break read;
            if (needsMap) {
                const init = fresh.find(entry => entry.recording?.map && entry.recording.initialization === info.initialization);
                if (!init) throw permanent('SOURCE_PROTOCOL_ERROR');
                if (!await append(init, {...init.recording!, volume: current.number})) break read;
            }
            const discontinuity = elapsed > 0 && !current.segments;
            if (!await append(segment, {...info, volume: current.number, discontinuity})) break read;
            elapsed += info.duration;
            lastSequence = info.sequence;
            lastAdvance = performance.now();
            boundary = false;
            if (!previous) deadline = lastAdvance + Math.max(0, recording.durationSeconds - elapsed) * 1000 + 1000;
            previous = info;
        }
        const tail = fresh.at(-1)?.data;
        if (elapsed >= recording.durationSeconds || stopped() || savedBytes() >= recording.maxBytes ||
            (tail && new TextDecoder().decode(tail).includes(trailer))) break;
        if (performance.now() - lastAdvance > 60000) throw retryable('LIVE_STALLED');
        const wait = Math.max(1000, Math.min(6000, Math.round(latest.duration * 500)));
        await abortableDelay(Math.min(wait, Math.max(20, deadline - performance.now())), context.signal);
    }
    if (!elapsed) throw permanent('RECORDING_EMPTY');
    await seal(current);
}
