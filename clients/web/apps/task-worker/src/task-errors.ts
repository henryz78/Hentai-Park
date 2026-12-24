import { diagnosticCode } from '@hentai-park/source-contract';

export function errorCode(error: unknown, fallback: string) {
    return diagnosticCode(error && typeof error === 'object' && 'code' in error ? error.code : undefined, fallback);
}
export function retryable(code: string) { return Object.assign(new Error(code), { retryable: true, code }); }
export function permanent(code: string) { return Object.assign(new Error(code), { retryable: false, code }); }
export function classifySourceError(error: unknown) {
    const code = errorCode(error, 'SOURCE_NETWORK_ERROR');
    if (/AUTH|LOGIN|VERIFY|VERIFICATION|CHALLENGE|PERMISSION|UNAUTHORIZED|FORBIDDEN/i.test(code))
        return permanent(code);
    if (/PROTOCOL|INVALID|IDENTITY|SCHEMA|UNSUPPORTED|PARSE|BLOCKED|INCOMPATIBLE|CONFIG/i.test(code))
        return permanent(code);
    return retryable(code);
}
export function runtimeText(value: unknown, name: string, max = 512): string {
    if (typeof value !== 'string' || value.length === 0 || value.length > max || /[\u0000-\u001f\u007f]/.test(value))
        throw permanent(`INVALID_${name.toUpperCase()}`);
    return value;
}
export function aborted(signal?: AbortSignal) {
    if (signal?.aborted)
        throw signal.reason ?? permanent('CANCELLED');
}

export async function abortableDelay(ms: number, signal?: AbortSignal) {
    aborted(signal);
    await new Promise<void>((resolve, reject) => {
        const timer = setTimeout(done, ms);
        function done() {
            signal?.removeEventListener('abort', cancel);
            resolve();
        }
        function cancel() {
            clearTimeout(timer);
            reject(signal?.reason ?? permanent('CANCELLED'));
        }
        signal?.addEventListener('abort', cancel, { once: true });
    });
}
