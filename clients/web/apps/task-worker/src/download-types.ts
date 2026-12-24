import type { decodeImage } from '@hentai-park/source-host';

export interface TaskLease {
    taskId: string;
    leaseOwner: string;
    leaseExpiresAt: string;
    leaseGeneration: number;
}
export interface DownloadTaskAdapter {
    execute(task: Record<string, unknown>, context: DownloadContext): Promise<DownloadResult>;
}
export interface DownloadContext {
    lease: TaskLease;
    assertLease: () => void;
    signal?: AbortSignal;
}
export interface DownloadEntry {
    url: string;
    kind: string;
    data?: Uint8Array;
    key?: Uint8Array;
    iv?: Uint8Array;
    mediaContext?:string;image?:boolean;
    transform?:unknown;format?:string;blockIndex?:number;previewOnly?:boolean;
    identity?:string;
    recording?:{sequence:number;duration:number;discontinuity?:boolean;map?:boolean;initialization?:string;codec?:string;volume?:number};
    attachment?:{read(options:{signal?:AbortSignal;method?:'GET'|'HEAD';range?:string}):Promise<Response>};
}
export interface DownloadResult {
    status: 'completed' | 'retryable_failure' | 'permanent_failure';
    completedCount?: number;
    totalCount?: number;
    bytes?: number;
    failureCode?: string;
}
export interface SourceHostInvoker {
    artifact?:string;
    manifest?: {
        type?: string;
        category?: string;
        metadataOnly?: boolean;
        capabilities?: Record<string, boolean | undefined>;
        imageDecrypt?: Parameters<typeof decodeImage>[1];
    };
    invoke(method: string, params: unknown, options?: {
        signal?: AbortSignal;
        timeoutMs?: number;
    }): Promise<unknown>;
    fetchResource?(url: string, options?: {
        signal?: AbortSignal;
        mediaContext?:string;image?:boolean;
    }): Promise<Response>;
    mediaContext?(row:unknown):string|undefined;
    subscriptionContext?():Promise<string>;
    downloadPlan?(workId:string,nodeId:string,options:{signal?:AbortSignal;variant?:string;lineKey?:string}):Promise<{entries:Array<{url?:string;identity?:string;blockIndex?:number;previewOnly?:boolean;kind:string;data?:Uint8Array;format?:string;hls?:{manifest:string;keys:Record<string,string>};transform?:unknown;mediaContext?:string;attachment?:DownloadEntry['attachment']}>;release?:()=>Promise<void>}>;
}
export type SourceHostResolver = (source: string) => SourceHostInvoker | undefined;

export interface RecordingRequest {
    durationSeconds: number;
    maxBytes: number;
    stopRequested?: boolean;
}

export interface ContentId {
    source: string;
    workId: string;
    chapterId: string;
}
