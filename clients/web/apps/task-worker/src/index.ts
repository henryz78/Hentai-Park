import { downloadPlan } from './download-plan.js';
import { transferPlan, writeDownloadPart } from './download-transfer.js';
import { recordLive } from './recording.js';
import { aborted, abortableDelay, errorCode, classifySourceError, permanent, retryable, runtimeText } from './task-errors.js';
import type {
    DownloadContext, DownloadEntry, DownloadResult, DownloadTaskAdapter, RecordingRequest,
    SourceHostInvoker, SourceHostResolver, TaskLease,
} from './download-types.js';
export type {
    DownloadContext, DownloadResult, DownloadTaskAdapter, SourceHostInvoker, SourceHostResolver, TaskLease,
} from './download-types.js';
export { classifySourceError } from './task-errors.js';
import { DatabaseSync } from 'node:sqlite';
import { createHash, randomUUID } from 'node:crypto';
import { closeSync, existsSync, lstatSync, mkdirSync, openSync, readSync, realpathSync, rmSync, statSync } from 'node:fs';
import { mkdir, rename, rm } from 'node:fs/promises';
import { dirname, isAbsolute, join, relative, resolve, sep } from 'node:path';
export interface PendingTask {
    task_id: string;
    source: string;
    status: string;
}
export function recoverPendingTasks(db: DatabaseSync, includeQueued = true): PendingTask[] {
    const states = includeQueued ? "'queued','running','cancelling'" : "'running','cancelling'";
    return db.prepare(`SELECT task_id,source,status FROM download_tasks WHERE status IN (${states})`).all() as unknown as PendingTask[];
}
const DOWNLOAD_TRANSITIONS: Record<string, readonly string[]> = {
    pause: ['running'],
    resume: ['paused'],
    retry: ['failed'],
    cancel: ['queued', 'running', 'paused', 'failed'],
};
export function transitionDownloadStatus(db: DatabaseSync, taskId: string, operation: keyof typeof DOWNLOAD_TRANSITIONS, now = new Date()) {
    const row = db.prepare('SELECT status,recoverable,version,recording_json FROM download_tasks WHERE task_id=?').get(taskId) as {
        status?: string;
        recoverable?: number;
        version?: number;
        recording_json?:string|null;
    } | undefined;
    if (!row)
        throw Object.assign(new Error('Download task not found'), { code: 'NOT_FOUND' });
    if (!DOWNLOAD_TRANSITIONS[operation].includes(String(row.status)))
        throw Object.assign(new Error(`Invalid download transition ${operation}`), { code: 'INVALID_STATE' });
    if (operation === 'retry' && Number(row.recoverable) !== 1)
        throw Object.assign(new Error('Download task is not recoverable'), { code: 'NOT_RECOVERABLE' });
    const target = operation === 'pause' ? 'paused' : operation === 'resume' ? row.recording_json?'queued':'running' : operation === 'retry' ? 'queued' : 'cancelling';
    db.prepare("UPDATE download_tasks SET status=?,retry_count=retry_count+?,speed=NULL,bytes=(SELECT COALESCE(SUM(bytes),0) FROM download_files WHERE task_id=download_tasks.task_id AND status='completed'),updated_at=?,version=version+1 WHERE task_id=?").run(target, operation === 'retry' ? 1 : 0, now.toISOString(), taskId);
    db.prepare('UPDATE task_leases SET cancellation_requested=1,lease_expires_at=? WHERE task_id=?').run(now.toISOString(), taskId);
    return target;
}
export function acquireLease(db: DatabaseSync, taskId: string, owner: string, ttlMs = 30000) {
    const now = new Date();
    const expires = new Date(now.getTime() + ttlMs).toISOString();
    db.exec('BEGIN IMMEDIATE');
    try {
        const task = db.prepare('SELECT status FROM download_tasks WHERE task_id=?').get(taskId) as {
            status?: string;
        } | undefined;
        if (!task)
            throw Object.assign(new Error('Task not found'), { code: 'TASK_NOT_FOUND' });
        if (!['queued', 'running'].includes(String(task.status)))
            throw Object.assign(new Error('Task is not active'), { code: 'TASK_NOT_ACTIVE' });
        const row = db.prepare('SELECT lease_owner,lease_expires_at,lease_generation FROM task_leases WHERE task_id=?').get(taskId) as {
            lease_owner?: string;
            lease_expires_at?: string;
            lease_generation?: number;
        } | undefined;
        if (row && new Date(row.lease_expires_at ?? 0).getTime() > now.getTime())
            throw Object.assign(new Error('Lease is still active'), { code: 'LEASE_HELD' });
        const generation = (row?.lease_generation ?? 0) + 1;
        db.prepare(`INSERT INTO task_leases(task_id,lease_owner,lease_expires_at,heartbeat_at,lease_generation) VALUES(?,?,?,?,?) ON CONFLICT(task_id) DO UPDATE SET lease_owner=excluded.lease_owner,lease_expires_at=excluded.lease_expires_at,heartbeat_at=excluded.heartbeat_at,lease_generation=excluded.lease_generation,cancellation_requested=0`).run(taskId, owner, expires, now.toISOString(), generation);
        {
            db.prepare("UPDATE download_tasks SET status='running',speed=NULL,bytes=(SELECT COALESCE(SUM(bytes),0) FROM download_files WHERE task_id=download_tasks.task_id AND status='completed'),updated_at=?,version=version+1 WHERE task_id=?").run(now.toISOString(), taskId);
            recordEvent(db, 'download.statusChanged', 'download', taskId, { taskId, status: 'running' });
        }
        db.exec('COMMIT');
        return { taskId, leaseOwner: owner, leaseExpiresAt: expires, leaseGeneration: generation };
    }
    catch (e) {
        db.exec('ROLLBACK');
        throw e;
    }
}
export function assertLease(db: DatabaseSync, taskId: string, owner: string, generation: number, now = new Date()) {
    const row = db.prepare('SELECT lease_owner,lease_expires_at,lease_generation,cancellation_requested FROM task_leases WHERE task_id=?').get(taskId) as {
        lease_owner?: string;
        lease_expires_at?: string;
        lease_generation?: number;
        cancellation_requested?: number;
    } | undefined;
    const task = db.prepare('SELECT status FROM download_tasks WHERE task_id=?').get(taskId) as {
        status?: string;
    } | undefined;
    if (!row || task?.status !== 'running' || row.lease_owner !== owner || row.lease_generation !== generation || Number(row.cancellation_requested) !== 0 || new Date(row.lease_expires_at ?? 0).getTime() <= now.getTime() || db.prepare("SELECT 1 FROM deletion_intents WHERE task_id=? AND status='pending'").get(taskId))
        throw Object.assign(new Error('Lease fencing check failed'), { code: 'LEASE_FENCED' });
    return true;
}
export function releaseLeases(db: DatabaseSync, owner: string, now = new Date()) {
    const result = db.prepare('UPDATE task_leases SET lease_expires_at=?,recovered_at=? WHERE lease_owner=?').run(now.toISOString(), now.toISOString(), owner);
    return Number(result.changes);
}
export function canonicalDownloadPath(downloadDir: string, task: {
    task_id: unknown;
    resource_key: unknown;
}, file: {
    resource_key: unknown;
    path?: unknown;
}, extension?: 'bin' | 'm3u8') {
    const taskId = runtimeText(task.task_id, 'taskId', 4096), resourceKey = runtimeText(task.resource_key, 'resourceKey', 4096), fileKey = runtimeText(file.resource_key, 'fileResourceKey', 8192);
    const prefix = `${resourceKey}:file:`;
    if (!fileKey.startsWith(prefix))
        throw permanent('DOWNLOAD_PATH_INVALID');
    const raw = fileKey.slice(prefix.length);
    if (!/^(?:0|[1-9]\d{0,4})$/.test(raw) || Number(raw) > 20000)
        throw permanent('DOWNLOAD_PATH_INVALID');
    const folder = join(resolve(downloadDir), createHash('sha256').update(taskId).digest('hex')), stem = String(Number(raw)).padStart(6, '0');
    const bin = safePath(downloadDir, join(folder, `${stem}.bin`)), manifest = safePath(downloadDir, join(folder, `${stem}.m3u8`));
    if (extension !== undefined) {
        if (extension !== 'bin' && extension !== 'm3u8')
            throw permanent('DOWNLOAD_PATH_INVALID');
        return extension === 'bin' ? bin : manifest;
    }
    const candidates = [bin, manifest].filter(path => existsSync(path));
    if (candidates.length > 1)
        throw permanent('DOWNLOAD_PATH_INVALID');
    if (candidates.length === 1)
        return candidates[0]!;
    // The previous absolute root is never inspected. Only its filename can describe the expected extension.
    const basename = typeof file.path === 'string' ? file.path.replaceAll('\\', '/').split('/').at(-1) : undefined;
    const match = basename === `${stem}.bin` ? 'bin' : basename === `${stem}.m3u8` ? 'm3u8' : undefined;
    if (!match)
        throw permanent('DOWNLOAD_PATH_INVALID');
    return match === 'bin' ? bin : manifest;
}
function markFileFailure(db: DatabaseSync, taskId: string, code: string, recoverable: boolean) { const now = new Date().toISOString(); const result = db.prepare("UPDATE download_tasks SET status='failed',speed=NULL,bytes=(SELECT COALESCE(SUM(bytes),0) FROM download_files WHERE task_id=download_tasks.task_id AND status='completed'),failure_code=?,recoverable=?,updated_at=?,version=version+1 WHERE task_id=? AND status!='cancelled' AND (status!='failed' OR failure_code IS NOT ?)").run(code, recoverable ? 1 : 0, now, taskId, code); if (Number(result.changes))
    recordEvent(db, 'download.statusChanged', 'download', taskId, { taskId, status: 'failed', failureCode: code }); }
export function reconcileDeletionIntents(db: DatabaseSync, downloadDir?: string, removeFile?: (path: string) => void, canDelete: (taskId: string) => boolean = () => true) {
    const intents = db.prepare("SELECT intent_id,resource_key,task_id FROM deletion_intents WHERE status='pending' ORDER BY requested_at").all() as unknown as Array<Record<string, unknown>>;
    let completed = 0;
    db.exec('BEGIN IMMEDIATE');
    try {
        for (const intent of intents) {
            const resourceKey = typeof intent.resource_key === 'string' ? intent.resource_key : '';
            const taskId = typeof intent.task_id === 'string' ? intent.task_id : null;
            if (taskId && !canDelete(taskId))
                continue;
            const task = taskId ? db.prepare('SELECT task_id,resource_key FROM download_tasks WHERE task_id=?').get(taskId) as {
                task_id: unknown;
                resource_key: unknown;
            } | undefined : undefined;
            const files = db.prepare('SELECT * FROM download_files WHERE resource_key=? OR task_id=?').all(resourceKey, taskId) as unknown as Array<Record<string, unknown>>;
            const paths: string[] = [];
            let invalidPath = false;
            for (const file of files) {
                try {
                    if (!downloadDir || !task)
                        throw permanent('DOWNLOAD_PATH_INVALID');
                    paths.push(canonicalDownloadPath(downloadDir, task, { resource_key: file.resource_key, path: file.path }));
                }
                catch {
                    invalidPath = true;
                    break;
                }
            }
            if (invalidPath) {
                if (taskId)
                    markFileFailure(db, taskId, 'DOWNLOAD_PATH_INVALID', false);
                continue;
            }
            for (const [index, file] of files.entries()) {
                if (paths[index]) {
                    if (!removeFile)
                        throw permanent('FILE_REMOVER_UNAVAILABLE');
                    removeFile(paths[index]!);
                }
                if (typeof file.id === 'number')
                    db.prepare('DELETE FROM download_files WHERE id=?').run(file.id);
            }
            if (taskId)
                db.prepare('DELETE FROM download_tasks WHERE task_id=?').run(taskId);
            if (typeof intent.intent_id !== 'string')
                continue;
            db.prepare("UPDATE deletion_intents SET status='completed',completed_at=? WHERE intent_id=?").run(new Date().toISOString(), intent.intent_id);
            if (taskId)
                recordEvent(db, 'download.statusChanged', 'download', taskId, { taskId });
            completed += 1;
        }
        // resource_key 唯一，处理完的意图留下会挡住同一章节的下一次删除，旧版本留下的也一并清除。
        db.exec("DELETE FROM deletion_intents WHERE status='completed'");
        db.exec('COMMIT');
    }
    catch (error) {
        try {
            db.exec('ROLLBACK');
        }
        catch { }
        throw error;
    }
    return completed;
}
export function reconcileDownloadFiles(db: DatabaseSync, downloadDir: string | undefined, fileExists: (path: string) => boolean = existsSync, verifyHashes = true) {
    const files = db.prepare('SELECT f.*,t.resource_key AS task_resource_key FROM download_files f JOIN download_tasks t ON t.task_id=f.task_id').all() as unknown as Array<Record<string, unknown>>;
    let missing = 0;
    db.exec('BEGIN IMMEDIATE');
    try {
        for (const file of files) {
            let path: string;
            try {
                if (!downloadDir)
                    throw permanent('DOWNLOAD_PATH_INVALID');
                path = canonicalDownloadPath(downloadDir, { task_id: file.task_id, resource_key: file.task_resource_key }, { resource_key: file.resource_key, path: file.path });
            }
            catch {
                missing++;
                db.prepare("UPDATE download_files SET status='pending',updated_at=? WHERE id=?").run(new Date().toISOString(), Number(file.id));
                markFileFailure(db, String(file.task_id), 'DOWNLOAD_PATH_INVALID', false);
                continue;
            }
            if (file.path !== path)
                db.prepare('UPDATE download_files SET path=?,updated_at=? WHERE id=?').run(path, new Date().toISOString(), Number(file.id));
            if (file.status !== 'completed')
                continue;
            let exists = fileExists(path);
            if (exists && existsSync(path)) {
                exists = statSync(path).size === Number(file.bytes);
                const checkpoint = db.prepare('SELECT checkpoint_json FROM restore_checkpoints WHERE task_id=?').get(String(file.task_id)) as Record<string, unknown> | undefined;
                const hashes = checkpoint ? JSON.parse(String(checkpoint.checkpoint_json)).hashes as Record<string, string> | undefined : undefined;
                const expectedDigest = typeof file.sha256 === 'string' && file.sha256 ? file.sha256 : hashes?.[String(file.resource_key)];
                if (exists && verifyHashes && expectedDigest)
                    exists = fileDigest(path) === expectedDigest;
            }
            if (!exists) {
                missing += 1;
                db.prepare("UPDATE download_files SET status='pending',updated_at=? WHERE id=?").run(new Date().toISOString(), file.id as number);
                if (typeof file.task_id === 'string')
                    markFileFailure(db, file.task_id, 'FILE_MISSING', true);
            }
        }
        db.exec('COMMIT');
    }
    catch (error) {
        try {
            db.exec('ROLLBACK');
        }
        catch { }
        throw error;
    }
    return missing;
}
export function appendOutboxEvent(db: DatabaseSync, event: {
    eventId: string;
    sequence: number;
    eventType: string;
    aggregateType: string;
    aggregateId: string;
    aggregateVersion: number;
    eventVersion: number;
    payload: unknown;
}) {
    db.exec('BEGIN IMMEDIATE');
    try {
        appendOutboxEventInTransaction(db, event);
        db.exec('COMMIT');
    }
    catch (error) {
        db.exec('ROLLBACK');
        throw error;
    }
}
function appendOutboxEventInTransaction(db: DatabaseSync, event: {
    eventId: string;
    sequence: number;
    eventType: string;
    aggregateType: string;
    aggregateId: string;
    aggregateVersion: number;
    eventVersion: number;
    payload: unknown;
}) { const now = new Date().toISOString(); db.prepare('INSERT INTO domain_events(event_id,sequence,event_type,aggregate_type,aggregate_id,aggregate_version,event_version,created_at,payload_json) VALUES(?,?,?,?,?,?,?,?,?)').run(event.eventId, event.sequence, event.eventType, event.aggregateType, event.aggregateId, event.aggregateVersion, event.eventVersion, now, JSON.stringify(event.payload)); db.prepare('INSERT INTO event_outbox(event_id) VALUES(?)').run(event.eventId); }
function recordEvent(db: DatabaseSync, eventType: string, aggregateType: string, aggregateId: string, payload: unknown, eventId = randomUUID()) {
    const sequence = Number((db.prepare('SELECT COALESCE(MAX(sequence),0)+1 AS value FROM domain_events').get() as {
        value: number;
    }).value);
    const eventVersion = Number((db.prepare('SELECT COALESCE(MAX(event_version),0)+1 AS value FROM domain_events WHERE aggregate_type=? AND aggregate_id=?').get(aggregateType, aggregateId) as {
        value: number;
    }).value);
    const row = aggregateType === 'download' ? db.prepare('SELECT version FROM download_tasks WHERE task_id=?').get(aggregateId) : db.prepare('SELECT version FROM subscriptions WHERE subscription_id=?').get(aggregateId);
    appendOutboxEventInTransaction(db, { eventId, sequence, eventType, aggregateType, aggregateId, aggregateVersion: Number((row as {
            version?: number;
        } | undefined)?.version ?? eventVersion), eventVersion, payload });
}
export function claimOutbox(db: DatabaseSync, limit = 100) {
    const rows = db.prepare('SELECT o.event_id,e.sequence,e.event_type,e.aggregate_type,e.aggregate_id,e.payload_json FROM event_outbox o JOIN domain_events e ON e.event_id=o.event_id WHERE o.published_at IS NULL ORDER BY e.sequence LIMIT ?').all(limit) as unknown as Array<Record<string, unknown>>;
    return rows;
}
export function markOutboxPublished(db: DatabaseSync, eventId: string) {
    db.prepare('UPDATE event_outbox SET published_at=?,attempts=attempts+1 WHERE event_id=? AND published_at IS NULL').run(new Date().toISOString(), eventId);
}
export function deliverOnce(db: DatabaseSync, eventId: string, consumerId: string) {
    const result = db.prepare('INSERT OR IGNORE INTO event_deliveries(event_id,consumer_id,delivered_at) VALUES(?,?,?)').run(eventId, consumerId, new Date().toISOString());
    return Number(result.changes) === 1;
}
export interface ObservedContent {contentId:string;contentVersion?:string;kind?:string;title?:string;workId?:string;chapterId?:string;postSnapshot?:Record<string,unknown>;postLocator?:Record<string,unknown>;}
export function checkSubscription(db: DatabaseSync, subscriptionId: string, observed: readonly ObservedContent[]) {
    db.exec('BEGIN IMMEDIATE');
    try {
        const now = new Date().toISOString();
        const hasSnapshotCol = db.prepare('PRAGMA table_info(subscription_events)').all().some(col => (col as { name?: string }).name === 'post_snapshot_json');
        const subscription = db.prepare('SELECT baseline,source,dimension,target,notify FROM subscriptions WHERE subscription_id=? AND enabled=1').get(subscriptionId) as {
            baseline: string | null;source:string;dimension:string;target:string;notify:number;
        } | undefined;
        if (!subscription) {
            db.exec('COMMIT');
            return;
        }
        const newItems: ObservedContent[] = [];
        for (const item of observed) {
            runtimeText(item.contentId, 'contentId');
            if (item.contentVersion !== undefined)
                runtimeText(item.contentVersion, 'contentVersion');
            const identity=JSON.stringify([item.kind??'work',item.contentId]);
            const result = db.prepare('INSERT OR IGNORE INTO subscription_seen(subscription_id,content_id,observed_at,content_version) VALUES(?,?,?,?)').run(subscriptionId, identity, now, item.contentVersion ?? null);
            if (Number(result.changes) === 1)
                newItems.push(item);
        }
        db.prepare("UPDATE subscriptions SET baseline=COALESCE(baseline,?),last_success=?,failures=0,updated_at=?,version=version+1 WHERE subscription_id=?").run(now, now, now, subscriptionId);
        if (subscription.baseline !== null)
            for (const item of newItems) {
                const contentKey=createHash('sha256').update(JSON.stringify([subscription.source,item.kind??'work',item.contentId])).digest('hex');
                const prior=db.prepare('SELECT event_id FROM subscription_events WHERE content_key=?').get(contentKey);
                if(prior){db.prepare('INSERT OR IGNORE INTO subscription_event_targets VALUES(?,?)').run(prior.event_id,subscriptionId);if(subscription.notify===1){const existing=db.prepare('SELECT payload_json FROM subscription_events WHERE event_id=?').get(prior.event_id);const payload=JSON.parse(String(existing?.payload_json??'{}'));if(payload.notify!==true){payload.notify=true;db.prepare('UPDATE subscription_events SET payload_json=? WHERE event_id=?').run(JSON.stringify(payload),prior.event_id);recordEvent(db,'subscription.updated','subscription',subscriptionId,{...payload,eventId:prior.event_id});}}continue;}
                const eventId = randomUUID();
                const locator = item.postLocator ?? (item.kind === 'post' ? { method: 'subscriptionUpdates', dimension: subscription.dimension, target: subscription.target } : undefined);
                const payload={contentId:item.contentId,contentVersion:item.contentVersion,kind:item.kind,title:item.title,workId:item.workId,chapterId:item.chapterId,...(locator?{postLocator:locator}:{}),source:subscription.source,subscriptionId,notify:subscription.notify===1};
                if (hasSnapshotCol) {
                    db.prepare('INSERT INTO subscription_events(event_id,subscription_id,content_id,observed_at,content_version,payload_json,content_key,post_snapshot_json) VALUES(?,?,?,?,?,?,?,?)').run(eventId, subscriptionId, item.contentId, now, item.contentVersion ?? null, JSON.stringify(payload), contentKey, item.postSnapshot ? JSON.stringify(item.postSnapshot) : null);
                } else {
                    db.prepare('INSERT INTO subscription_events(event_id,subscription_id,content_id,observed_at,content_version,payload_json,content_key) VALUES(?,?,?,?,?,?,?)').run(eventId, subscriptionId, item.contentId, now, item.contentVersion ?? null, JSON.stringify(payload), contentKey);
                }
                db.prepare('INSERT INTO subscription_event_targets VALUES(?,?)').run(eventId,subscriptionId);
                recordEvent(db, 'subscription.updated', 'subscription', subscriptionId, payload, eventId);
            }
        db.prepare('INSERT INTO subscription_checks(subscription_id,checked_at,success) VALUES(?,?,1)').run(subscriptionId, now);
        recordEvent(db, 'subscription.updated', 'subscription', subscriptionId, { subscriptionId, kind: 'check', success: true, checkedAt: now });
        db.exec('COMMIT');
    }
    catch (error) {
        db.exec('ROLLBACK');
        throw error;
    }
}
export interface WorkerSchedulerOptions {
    owner?: string;
    intervalMs?: number;
    leaseTtlMs?: number;
    maxConcurrentTasks?: number;
    downloadSettings?:()=>{siteConcurrency:number;taskConcurrency:number;pageConcurrency:number};
    taskTimeoutMs?: number;
    subscriptionTimeoutMs?: number;
    subscriptionIntervalMs?: number;
    subscriptionSettings?:()=>{enabled:boolean;intervalMs:number};
    downloadDir?: string;
    outboxBatchSize?: number;
    processTask?: (task: PendingTask, lease: TaskLease, signal?: AbortSignal) => Promise<void> | void;
    downloadAdapter?: DownloadTaskAdapter;
    pollSubscription?: (subscription: Record<string, unknown>) => Promise<readonly {
        contentId: string;
        contentVersion?: string;
    }[]>;
    subscriptionAdapter?: SubscriptionAdapter;
    publishEvent?: (event: Record<string, unknown>) => Promise<void> | void;
    publishTelemetry?: (telemetry: Record<string, unknown>) => void;
    removeFile?: (path: string) => void;
    fileExists?: (path: string) => boolean;
    onError?: (error: unknown) => void;
}
export interface SubscriptionAdapter {
    fetch(subscription: Record<string, unknown>, options?: {
        signal?: AbortSignal;
    }): Promise<readonly ObservedContent[]|SubscriptionBatch>;
}
export interface SubscriptionBatch {items:ObservedContent[];complete:boolean;cursor?:string;context?:string;visited?:string[];}
interface FileCommit {
    db: DatabaseSync;
    context: DownloadContext;
    taskId: string;
    resourceKey: string;
    fileKey: string;
    path: string;
    entry: DownloadEntry;
    size: number;
    digest: string;
    hasSha256Col: boolean;
    legacyHashes: Record<string,string>;
    planFingerprint: string;
    completed: number;
    bytes: number;
    total: number;
    recordedSeconds?: number;
    publish: boolean;
}

function commitDownloadFile({
    db, context, taskId, resourceKey, fileKey, path, entry, size, digest, hasSha256Col,
    legacyHashes, planFingerprint, completed, bytes, total, recordedSeconds, publish,
}: FileCommit) {
    const metaJson = JSON.stringify({kind:entry.kind,format:entry.format,transform:entry.transform,recording:entry.recording,blockIndex:entry.blockIndex,previewOnly:entry.previewOnly});
    db.exec('BEGIN IMMEDIATE');
    try {
        context.assertLease();
        const now = new Date().toISOString();
        if (hasSha256Col) {
            db.prepare("INSERT INTO download_files(task_id,resource_key,path,status,bytes,created_at,updated_at,metadata_json,sha256) VALUES(?,?,?,'completed',?,?,?,?,?) ON CONFLICT(resource_key) DO UPDATE SET path=excluded.path,status='completed',bytes=excluded.bytes,updated_at=excluded.updated_at,metadata_json=excluded.metadata_json,sha256=excluded.sha256").run(taskId, fileKey, path, size, now, now, metaJson, digest);
        } else {
            db.prepare("INSERT INTO download_files(task_id,resource_key,path,status,bytes,created_at,updated_at,metadata_json) VALUES(?,?,?,'completed',?,?,?,?) ON CONFLICT(resource_key) DO UPDATE SET path=excluded.path,status='completed',bytes=excluded.bytes,updated_at=excluded.updated_at,metadata_json=excluded.metadata_json").run(taskId, fileKey, path, size, now, now, metaJson);
            legacyHashes[fileKey] = digest;
            db.prepare('INSERT INTO restore_checkpoints(task_id,checkpoint_json,updated_at) VALUES(?,?,?) ON CONFLICT(task_id) DO UPDATE SET checkpoint_json=excluded.checkpoint_json,updated_at=excluded.updated_at').run(taskId, JSON.stringify({ hashes: legacyHashes, planFingerprint }), now);
        }
        if (recordedSeconds === undefined) {
            db.prepare('UPDATE download_tasks SET completed_count=?,total_count=?,bytes=?,updated_at=?,version=version+1 WHERE task_id=?')
                .run(completed, total, bytes, now, taskId);
        } else {
            // Commit only actual media duration and preserve concurrently requested stop flags.
            db.prepare(`UPDATE download_tasks SET completed_count=?,total_count=?,bytes=?,updated_at=?,version=version+1,
                recording_json=json_set(recording_json,'$.recordedSeconds',?) WHERE task_id=?`)
                .run(completed, total, bytes, now, recordedSeconds, taskId);
        }
        if (publish) {
            recordEvent(db, 'download.statusChanged', 'download', taskId, {
                taskId, resourceKey, completedCount: completed, totalCount: total, bytes,
            });
        }
        db.exec('COMMIT');
    } catch (error) {
        db.exec('ROLLBACK');
        throw error;
    }
}
export class SourceHostDownloadAdapter implements DownloadTaskAdapter {
    private readonly resolve: SourceHostResolver;
    private readonly options?: {
        db: DatabaseSync;
        downloadDir: string;
        maxFileBytes?: number;
        pageConcurrency?:()=>number;
        recordingVolumeSegments?:number;
        publishTelemetry?:(telemetry:Record<string,unknown>)=>void;
    };
    constructor(resolve: SourceHostResolver, options?: {
        db: DatabaseSync;
        downloadDir: string;
        maxFileBytes?: number;
        pageConcurrency?:()=>number;
        recordingVolumeSegments?:number;
        publishTelemetry?:(telemetry:Record<string,unknown>)=>void;
    }) { this.resolve = resolve; this.options = options; }
    async execute(task: Record<string, unknown>, context: DownloadContext): Promise<DownloadResult> {
        context.assertLease();
        const source = runtimeText(task.source, 'source');
        const recording = task.recording_json ? JSON.parse(String(task.recording_json)) as RecordingRequest : undefined;
        const host:SourceHostInvoker|undefined = recording?.stopRequested?{manifest:{type:'video',category:'live'},invoke:async()=>{throw permanent('RECORDING_STOPPED');},fetchResource:async()=>{throw permanent('RECORDING_STOPPED');}}:this.resolve(source);
        if (!host)
            throw retryable('SOURCE_HOST_UNAVAILABLE');
        if (!this.options || !host.fetchResource || !host.manifest)
            throw permanent('DOWNLOAD_STORAGE_UNAVAILABLE');
        if(recording&&(!Number.isSafeInteger(recording.durationSeconds)||recording.durationSeconds<1||recording.durationSeconds>3600||!Number.isSafeInteger(recording.maxBytes)||recording.maxBytes<1024||recording.maxBytes>2*1024*1024*1024||host.manifest.category!=='live'))throw permanent('INVALID_RECORDING');
        if (host.manifest.metadataOnly || host.manifest.category === 'live'&&!recording)
            throw permanent('UNSUPPORTED');
        const workId = runtimeText(task.work_id, 'workId');
        const chapterId = runtimeText(task.chapter_id, 'chapterId');
        const variant = runtimeText(task.variant, 'variant', 128);
        if (/^[A-Za-z][A-Za-z0-9+.-]*:|^\/\//.test(variant))
            throw permanent('INVALID_VARIANT');
        const resourceKey = runtimeText(task.resource_key, 'resourceKey', 4096);
        const params = { source, workId, chapterId };
        const lineKey = typeof task.line_key === 'string' ? task.line_key : undefined;
        const {entries, release} = recording ? {entries: [] as DownloadEntry[], release: undefined}
            : await downloadPlan(this.options.db, host, params, context, variant, lineKey);
        try {
            const db = this.options.db;
            const taskId = runtimeText(task.task_id, 'taskId', 4096);
            // Resume only an unchanged complete plan. This checks plan identity and local
            // integrity; it does not claim remote URLs are immutable snapshots.
            const directFormats = new Set(['mp4','webm','mkv','mov','mp3','m4a','aac','wav','flac','ogg','opus']);
            for (const entry of entries) {
                if ((entry.kind === 'video' || entry.kind === 'audio') && entry.format && !directFormats.has(entry.format.toLowerCase()))
                    throw permanent('UNSUPPORTED');
            }
            const stablePlan=entries.every(entry=>entry.data!==undefined||entry.url.length>0||entry.identity!==undefined);
            const planContext=await host.subscriptionContext?.();let planFingerprint=createHash('sha256').update(JSON.stringify([host.artifact??null,planContext??null,source,workId,chapterId,variant,entries.map(entry=>({identity:entry.identity,url:entry.url,kind:entry.kind,format:entry.format,transform:entry.transform,blockIndex:entry.blockIndex,previewOnly:entry.previewOnly,data:entry.data?createHash('sha256').update(entry.data).digest('hex'):undefined}))])).digest('hex');
            const checkpointRow=db.prepare('SELECT checkpoint_json FROM restore_checkpoints WHERE task_id=?').get(taskId);const checkpoint=checkpointRow?JSON.parse(String(checkpointRow.checkpoint_json)):undefined;
            if(recording?.stopRequested&&typeof checkpoint?.planFingerprint==='string')planFingerprint=checkpoint.planFingerprint;
            const existingFiles=db.prepare('SELECT resource_key,path FROM download_files WHERE task_id=?').all(taskId) as {resource_key:string;path:string}[];
            if(recording&&!recording.stopRequested&&existingFiles.length&&checkpoint?.planFingerprint!==planFingerprint)throw permanent('RECORDING_CONTEXT_CHANGED');
            if(!recording&&task.status!=='completed'&&existingFiles.length&&(checkpoint?.planFingerprint!==planFingerprint||!stablePlan)){context.assertLease();for(const file of existingFiles){const path=canonicalDownloadPath(this.options!.downloadDir,{task_id:taskId,resource_key:resourceKey},file);await rm(path,{force:true});}db.exec('SAVEPOINT reset_plan');try{context.assertLease();db.prepare('DELETE FROM download_files WHERE task_id=?').run(taskId);db.prepare('DELETE FROM restore_checkpoints WHERE task_id=?').run(taskId);db.prepare('UPDATE download_tasks SET completed_count=0,total_count=0,bytes=0 WHERE task_id=?').run(taskId);db.exec('RELEASE reset_plan');}catch(error){db.exec('ROLLBACK TO reset_plan;RELEASE reset_plan');throw error;}}
            const folder = join(resolve(this.options!.downloadDir), createHash('sha256').update(taskId).digest('hex'));
            mkdirSync(this.options!.downloadDir, { recursive: true });
            safePath(this.options!.downloadDir, folder);
            await mkdir(folder, { recursive: true });
            const hasSha256Col = db.prepare('PRAGMA table_info(download_files)').all().some(col => (col as { name?: string }).name === 'sha256');
            const legacyHashes: Record<string, string> = checkpoint?.hashes && typeof checkpoint.hashes === 'object' ? { ...(checkpoint.hashes as Record<string, string>) } : {};
            if (!checkpoint || checkpoint.planFingerprint !== planFingerprint) {
                db.prepare('INSERT INTO restore_checkpoints(task_id,checkpoint_json,updated_at) VALUES(?,?,?) ON CONFLICT(task_id) DO UPDATE SET checkpoint_json=excluded.checkpoint_json,updated_at=excluded.updated_at').run(taskId, JSON.stringify({ ...(hasSha256Col ? {} : { hashes: legacyHashes }), planFingerprint }), new Date().toISOString());
            }
            let bytes = 0;
            let count = 0;
            let recordedSeconds = 0;
        let lastMilestoneEventAt = 0;
            let received=0,currentReceived=0,lastReceived=0,lastSample=performance.now();const inflight=new Map<number,number>();
            const transferAbort=new AbortController();
            const transferSignal=context.signal?AbortSignal.any([context.signal,transferAbort.signal]):transferAbort.signal;
            const sample=()=>{const at=performance.now(),elapsed=at-lastSample;if(elapsed<1000)return;const speed=Math.max(0,Math.round((received-lastReceived)*1000/elapsed));
                context.assertLease();aborted(transferSignal);
                const total=bytes+currentReceived;
                const prior=db.prepare('SELECT bytes,speed,total_count FROM download_tasks WHERE task_id=?').get(taskId) as {bytes:number;speed:number|null;total_count:number}|undefined;
                if(prior&&(prior.bytes!==total||prior.speed!==speed||prior.total_count!==entries.length)){
                    db.prepare('UPDATE download_tasks SET bytes=?,speed=?,total_count=?,updated_at=? WHERE task_id=?').run(total,speed,entries.length,new Date().toISOString(),taskId);
                    this.options?.publishTelemetry?.({eventType:'download.telemetry',taskId,resourceKey,status:'running',bytes:total,speed,completedCount:count,totalCount:entries.length});
                }
                lastSample=at;lastReceived=received;
            };
            const progress=setInterval(()=>{try{sample();}catch(error){transferAbort.abort(error);}},1000);
            progress.unref();
            // 任务归属不逐块查库：progress 每秒核对一次，失效即中止传输；落盘和提交前仍各查一次。
            const receiveFor=(index:number)=>(size:number)=>{aborted(transferSignal);received+=size;inflight.set(index,(inflight.get(index)??0)+size);currentReceived=[...inflight.values()].reduce((a,b)=>a+b,0);};
            const reset = (index: number) => {
                inflight.delete(index);
                currentReceived = [...inflight.values()].reduce((a, b) => a + b, 0);
            };
            const transfer = async (index: number, reserved = 0) => {
                const receive=receiveFor(index);
                context.assertLease();
                aborted(context.signal);
                const entry = entries[index]!;
                const fileKey = `${resourceKey}:file:${index}`;
                const path = canonicalDownloadPath(this.options!.downloadDir, { task_id: taskId, resource_key: resourceKey }, { resource_key: fileKey }, entry.kind === 'manifest' || entry.kind === 'child-manifest' ? 'm3u8' : 'bin');
                const prior = db.prepare(hasSha256Col ? 'SELECT path,bytes,status,sha256 FROM download_files WHERE resource_key=? AND task_id=?' : 'SELECT path,bytes,status FROM download_files WHERE resource_key=? AND task_id=?').get(fileKey, taskId) as Record<string, unknown> | undefined;
                const expectedHash = typeof prior?.sha256 === 'string' && prior.sha256 ? prior.sha256 : legacyHashes[fileKey];
                if (prior?.status === 'completed' && prior.path === path && existsSync(path) && statSync(path).size === Number(prior.bytes)&&typeof expectedHash==='string'&&fileDigest(path)===expectedHash&&(!entry.data||expectedHash===createHash('sha256').update(entry.data).digest('hex'))) {
                    bytes += Number(prior.bytes);
                    count++;
                    return;
                }
                const part = safePath(this.options!.downloadDir, `${path}.${context.lease.leaseGeneration}.part`);
                const headroom = recording && entry.kind !== 'manifest'
                    ? Math.max(reserved, Math.min(1024 * 1024, Math.floor(recording.maxBytes / 2))) : 0;
                try {
                    const {size, digest} = await writeDownloadPart({
                        entry, part, host, context, receive, transferSignal, maxFileBytes: this.options!.maxFileBytes,
                        recordingRemaining: recording ? recording.maxBytes - bytes - headroom : undefined,
                    });
                    context.assertLease();
                    aborted(context.signal);
                    safePath(this.options!.downloadDir, path);
                    await rename(part, path);
                    const nowMs = performance.now();
                    const publish = count === 0 || (!recording && count + 1 >= entries.length) ||
                        entry.kind === 'manifest' || nowMs - lastMilestoneEventAt >= 2500;
                    const duration = entry.kind === 'segment' && !entry.recording?.map ? entry.recording?.duration ?? 0 : 0;
                commitDownloadFile({
                        db, context, taskId, resourceKey, fileKey, path, entry, size, digest, hasSha256Col, legacyHashes,
                        planFingerprint, completed: count + 1, bytes: bytes + size, total: entries.length, publish,
                    recordedSeconds: recording ? recordedSeconds + duration : undefined,
                    });
                    if (recording) recordedSeconds += duration;
                if (publish) lastMilestoneEventAt = nowMs;
                    bytes += size;
                    reset(index);
                    count++;
                    this.options?.publishTelemetry?.({
                    eventType:'download.telemetry', taskId, resourceKey, status:'running', bytes,
                    completedCount:count, totalCount:entries.length, recordedSeconds: recording ? recordedSeconds : undefined,
                });
                }
                catch (error) {
                    await rm(part, { force: true });
                    throw error;
                }
            };
            try {
                if (recording) {
                    const recorded = db.prepare('SELECT * FROM download_files WHERE task_id=? ORDER BY id').all(taskId);
                    for (const file of recorded) {
                        context.assertLease();
                        const metadata = JSON.parse(String(file.metadata_json));
                        if (!metadata.recording || file.resource_key !== `${resourceKey}:file:${entries.length}`)
                            throw permanent('INVALID_RECORDING_CHECKPOINT');
                        const path = canonicalDownloadPath(this.options!.downloadDir, {task_id: taskId, resource_key: resourceKey},
                            {resource_key: file.resource_key, path: file.path});
                        if (metadata.kind !== 'manifest') {
                            const digest = file.sha256 || legacyHashes[String(file.resource_key)];
                            if (file.status !== 'completed' || !existsSync(path) ||
                                statSync(path).size !== Number(file.bytes) || digest !== fileDigest(path))
                                throw permanent('RECORDING_FILES_MISSING');
                            if (!metadata.recording.map && Number.isFinite(metadata.recording.duration)) {
                            recordedSeconds += metadata.recording.duration;
                        }
                        bytes += Number(file.bytes);
                            count++;
                        }
                        // Manifests are verified or regenerated by recordLive, then counted by transfer.
                        entries.push({url: '', kind: String(metadata.kind), recording: metadata.recording});
                    }
                    const query = db.prepare('SELECT recording_json FROM download_tasks WHERE task_id=?');
                    await recordLive({
                        host, context, params, recording, entries, transfer,
                        volumeLimit: Math.floor(this.options.recordingVolumeSegments ?? 20000),
                        stopped: () => Boolean(JSON.parse(String(query.get(taskId)?.recording_json ?? '{}')).stopRequested),
                        savedBytes: () => bytes,
                    });
                } else {
                    const parallel = Math.min(16, Math.max(1, Math.floor(this.options.pageConcurrency?.() ?? 1)));
                    await transferPlan(entries, parallel, transferAbort, transferSignal, transfer, reset);
                }
                return {status: 'completed', completedCount: count, totalCount: entries.length, bytes};
            } finally {
                clearInterval(progress);
                resetTransferProgress(db, context.lease);
            }
        } finally {
            await release?.();
        }
    }
}
export class SourceHostSubscriptionAdapter implements SubscriptionAdapter {
    private readonly resolve: SourceHostResolver;
    constructor(resolve: SourceHostResolver) { this.resolve = resolve; }
    async fetch(subscription: Record<string, unknown>, options: {
        signal?: AbortSignal;
    } = {}) {
        const source = runtimeText(subscription.source, 'source');
        const host = this.resolve(source);
        if (!host)
            throw retryable('SOURCE_HOST_UNAVAILABLE');
        const dimension = runtimeText(subscription.dimension, 'dimension');
        const target = runtimeText(subscription.target, 'target',16384);
        const result: ObservedContent[] = [];
        const seen = new Set<string>();
        const saved=subscription.scan_state as {cursor?:string;items?:ObservedContent[];context?:string;visited?:string[]}|undefined;
        const context=await host.subscriptionContext?.()??createHash('sha256').update(JSON.stringify(host.manifest??{})).digest('hex');
        const unchanged=!subscription.context_hash||subscription.context_hash===context;
        if(saved?.context===context)for(const item of saved.items??[]){result.push(item);seen.add(JSON.stringify([item.kind??'work',item.contentId]));}
        let cursor: string | undefined=saved?.context===context?saved.cursor:undefined;
        const visited=new Set(saved?.context===context?saved.visited??[]:[]);
        const known=new Set(unchanged&&Array.isArray(subscription.known_ids)?subscription.known_ids as string[]:[]);
        for (let page = 0; page < 3; page++) {
            if (page > 0) await abortableDelay(300, options.signal);
            aborted(options.signal);
            let raw: unknown;
            try {
                raw = await host.invoke('subscriptionUpdates', { source, dimension, target, cursor }, options);
            }
            catch (error) {
                throw classifySourceError(error);
            }
            if(host.subscriptionContext&&await host.subscriptionContext()!==context)throw permanent('CANCELLED');
            if (!raw || typeof raw !== 'object' || Array.isArray(raw))
                throw permanent('SOURCE_PROTOCOL_ERROR');
            const response = raw as Record<string, unknown>;
            if (!Array.isArray(response.items)||response.items.length>20000||typeof response.hasNext!=='boolean'||response.windowed!==undefined&&typeof response.windowed!=='boolean')
                throw permanent('SOURCE_PROTOCOL_ERROR');
            for (const item of response.items) {
                if (!item || typeof item !== 'object' || Array.isArray(item))
                    throw permanent('SOURCE_PROTOCOL_ERROR');
                const value = item as Record<string, unknown>;
                if (value.source !== undefined && value.source !== source)
                    throw permanent('SOURCE_IDENTITY_MISMATCH');
                if (!['work', 'post', 'chapter'].includes(String(value.kind)))
                    throw permanent('SOURCE_PROTOCOL_ERROR');
                const contentId = runtimeText(value.id, 'contentId');
                const identity=JSON.stringify([String(value.kind),contentId]);
                if (!seen.has(identity)) {
                    seen.add(identity);
                    const postLocator = String(value.kind) === 'post' ? { method: 'subscriptionUpdates', dimension, target } : undefined;
                    const postSnapshot = String(value.kind) === 'post' && (Array.isArray(value.media) || typeof value.text === 'string' || typeof value.description === 'string')
                        ? { id: contentId, title: typeof value.title === 'string' ? value.title.slice(0, 2048) : contentId, text: typeof value.text === 'string' ? value.text.slice(0, 64000) : typeof value.description === 'string' ? value.description.slice(0, 64000) : '', date: typeof value.date === 'string' ? value.date : '', media: Array.isArray(value.media) ? value.media.slice(0, 100) : [] }
                        : undefined;
                    result.push({ contentId,kind:String(value.kind),title:typeof value.title==='string'?value.title.slice(0,2048):undefined,workId:value.workId===undefined?undefined:runtimeText(value.workId,'workId'),chapterId:value.chapterId===undefined?undefined:runtimeText(value.chapterId,'chapterId'), ...(postLocator ? { postLocator } : {}), ...(postSnapshot ? { postSnapshot } : {}), ...(value.contentVersion === undefined ? {} : { contentVersion: runtimeText(value.contentVersion, 'contentVersion') }) });
                }
                if (result.length > 20000)
                    throw permanent('SUBSCRIPTION_LIMIT');
            }
            if (!response.hasNext||response.windowed===true&&(!subscription.baseline||!unchanged?page===2:response.items.length>0&&response.items.every(item=>known.has(JSON.stringify([(item as Record<string,unknown>).kind,(item as Record<string,unknown>).id])))))
                return {items:result,complete:true,context};
            const next = runtimeText(response.cursor, 'cursor', 4096);
            if (next === cursor||visited.has(next)||visited.size>=20000)
                throw permanent('SOURCE_CURSOR_STALLED');
            visited.add(next);
            cursor = next;
        }
        return {items:result,complete:false,cursor,context,visited:[...visited]};
    }
}
function fileDigest(path: string) {
    const hash = createHash('sha256');
    const descriptor = openSync(path, 'r');
    try {
        const chunk = Buffer.allocUnsafe(65536);
        let count = 0;
        while ((count = readSync(descriptor, chunk, 0, chunk.length, null)) > 0)
            hash.update(chunk.subarray(0, count));
        return hash.digest('hex');
    }
    finally {
        closeSync(descriptor);
    }
}
function safePath(root: string, candidate: string) {
    const base = resolve(root);
    const target = resolve(candidate);
    const rel = relative(base, target);
    if (!rel || rel === '..' || rel.startsWith(`..${sep}`) || isAbsolute(rel))
        throw permanent('DOWNLOAD_PATH_FORBIDDEN');
    let ancestor = base;
    if (existsSync(base) && lstatSync(base).isSymbolicLink())
        throw permanent('DOWNLOAD_PATH_FORBIDDEN');
    for (const part of rel.split(sep)) {
        ancestor = join(ancestor, part);
        if (existsSync(ancestor) && lstatSync(ancestor).isSymbolicLink())
            throw permanent('DOWNLOAD_PATH_FORBIDDEN');
    }
    if (existsSync(base)) {
        let existing = target;
        while (!existsSync(existing))
            existing = dirname(existing);
        const actual = relative(realpathSync(base), realpathSync(existing));
        if (actual === '..' || actual.startsWith(`..${sep}`) || isAbsolute(actual))
            throw permanent('DOWNLOAD_PATH_FORBIDDEN');
    }
    return target;
}
export class WorkerScheduler {
    private readonly db: DatabaseSync;
    private readonly options: WorkerSchedulerOptions;
    private timer: ReturnType<typeof setTimeout> | undefined;
    private stopping = false;
    private running = false;
    private readonly active = new Map<string, {
        source: string;
        controller: AbortController;
        promise: Promise<void>;
    }>();
    private tickPromise?: Promise<void>;
    private subscriptionController?: AbortController;
    private subscriptionPromise?: Promise<void>;
    // 手动检查是一次性授权，只在当前进程内对点选的订阅版本有效。
    private readonly manualSubscriptions = new Map<string,number>();
    requestSubscriptionCheck(id:string,version:number){
        this.manualSubscriptions.set(id,version);
    }
    private reconciled = false;
    private readonly owner: string;
    private readonly intervalMs: number;
    private readonly leaseTtlMs: number;
    private readonly outboxBatchSize: number;
    constructor(db: DatabaseSync, options: WorkerSchedulerOptions = {}) {
        this.db = db;
        this.options = options;
        this.owner = options.owner ?? `worker:${randomUUID()}`;
        this.intervalMs = Math.max(10, options.intervalMs ?? 1000);
        this.leaseTtlMs = Math.max(1000, options.leaseTtlMs ?? 30000);
        this.outboxBatchSize = Math.max(1, options.outboxBatchSize ?? 50);
    }
    get isRunning() { return this.running && !this.stopping; }
    get activeCount() { return this.active.size; }
    get subscriptionIntervalMs() { return this.options.subscriptionSettings?.().intervalMs??this.options.subscriptionIntervalMs ?? 300000; }
    async start() {
        if (this.running)
            return;
        this.running = true;
        this.stopping = false;
        try {
            await this.tick();
            this.schedule();
        }
        catch (error) {
            this.running = false;
            this.stopping = true;
            throw error;
        }
    }
    async stop() {
        this.stopping = true;
        if (this.timer)
            clearTimeout(this.timer);
        this.timer = undefined;
        this.subscriptionController?.abort(permanent('WORKER_STOPPED'));
        for (const entry of this.active.values())
            entry.controller.abort(permanent('WORKER_STOPPED'));
        await this.tickPromise;
        await this.subscriptionPromise;
        await Promise.all([...this.active.values()].map(entry => entry.promise));
        releaseLeases(this.db, this.owner);
        this.running = false;
    }
    notifyControl(taskId: string) { this.active.get(taskId)?.controller.abort(permanent('TASK_CONTROLLED')); }
    async tick() {
        if (this.stopping)
            return;
        if (this.tickPromise)
            return this.tickPromise;
        this.tickPromise = this.performTick();
        try {
            await this.tickPromise;
        }
        finally {
            this.tickPromise = undefined;
        }
    }
    private async performTick() {
        if (this.stopping)
            return;
        for (const [taskId, entry] of this.active) {
            const row = this.db.prepare('SELECT status FROM download_tasks WHERE task_id=?').get(taskId) as {
                status?: string;
            } | undefined;
            if (!row || row.status !== 'running' || this.db.prepare("SELECT 1 FROM deletion_intents WHERE task_id=? AND status='pending'").get(taskId))
                entry.controller.abort(permanent('TASK_CONTROLLED'));
        }
        await this.processOutbox();
        const removeFile = this.options.removeFile ?? (this.options!.downloadDir ? (path: string) => rmSync(safePath(this.options!.downloadDir!, path), { force: true }) : undefined);
        reconcileDeletionIntents(this.db, this.options!.downloadDir, removeFile, taskId => !this.active.has(taskId));
        if (!this.reconciled) {
            reconcileDownloadFiles(this.db, this.options!.downloadDir, this.options.fileExists ?? existsSync, false);
            this.reconciled = true;
        }
        await this.processTasks();
        if (!this.subscriptionPromise && !this.stopping) {
            this.subscriptionPromise = this.processSubscriptions()
                .catch(error => this.options.onError?.(error))
                .finally(() => {
                    this.subscriptionPromise = undefined;
                });
        }
    }
    private schedule() {
        if (!this.stopping)
            this.timer = setTimeout(async () => {
                try {
                    await this.tick();
                }
                catch (error) {
                    this.options.onError?.(error);
                }
                finally {
                    this.schedule();
                }
            }, this.intervalMs);
    }
    private async processTasks() {
        const limits = this.options.downloadSettings?.();
        const sites = Math.max(1, limits?.siteConcurrency ?? 1);
        const perSite = Math.max(1, limits?.taskConcurrency ?? 1);
        const capacity = limits ? sites * perSite : this.options.maxConcurrentTasks ?? 3;
        const activeBySite = new Map<string, number>();
        for (const { source } of this.active.values()) {
            activeBySite.set(source, (activeBySite.get(source) ?? 0) + 1);
        }
        // Even a saturated worker must finish cancellations and recover interrupted recordings.
        for (const task of recoverPendingTasks(this.db, this.active.size < capacity)) {
            if (this.stopping || this.active.has(task.task_id))
                continue;
            if(task.status==='running'){
                const now=new Date().toISOString();this.db.exec('BEGIN IMMEDIATE');let recovered=false;
                try{const result=this.db.prepare("UPDATE download_tasks SET status=CASE WHEN json_extract(recording_json,'$.stopRequested')=1 THEN 'queued' ELSE 'paused' END,speed=NULL,updated_at=?,version=version+1 WHERE task_id=? AND status='running' AND recording_json IS NOT NULL AND NOT EXISTS(SELECT 1 FROM task_leases WHERE task_id=? AND lease_expires_at>? AND cancellation_requested=0)").run(now,task.task_id,task.task_id,now);recovered=Number(result.changes)>0;if(recovered)recordEvent(this.db,'download.statusChanged','download',task.task_id,{taskId:task.task_id,recoveredRecording:true});this.db.exec('COMMIT');}catch(error){this.db.exec('ROLLBACK');throw error;}if(recovered)continue;
            }
            if (task.status === 'cancelling') {
                this.db.exec('BEGIN IMMEDIATE');
                try {
                    this.db.prepare("UPDATE download_tasks SET status='cancelled',speed=NULL,bytes=(SELECT COALESCE(SUM(bytes),0) FROM download_files WHERE task_id=download_tasks.task_id AND status='completed'),updated_at=?,version=version+1 WHERE task_id=? AND status='cancelling'").run(new Date().toISOString(), task.task_id);
                    recordEvent(this.db, 'download.statusChanged', 'download', task.task_id, { taskId: task.task_id, status: 'cancelled' });
                    this.db.exec('COMMIT');
                }
                catch (error) {
                    this.db.exec('ROLLBACK');
                    throw error;
                }
                continue;
            }
            if (!this.options.processTask && !this.options.downloadAdapter)
                continue;
            if (this.active.size >= capacity) continue;
            const source = task.source;
            const count = activeBySite.get(source) ?? 0;
            if (limits && (count >= perSite || (count === 0 && activeBySite.size >= sites))) continue;
            let lease: TaskLease;
            try {
                lease = acquireLease(this.db, task.task_id, this.owner, this.leaseTtlMs);
            }
            catch (error) {
                if ((error as {
                    code?: string;
                }).code !== 'LEASE_HELD')
                    this.options.onError?.(error);
                continue;
            }
            const controller = new AbortController();
            const promise = this.runTask(task, lease, controller).catch(error => this.options.onError?.(error)).finally(() => this.active.delete(task.task_id));
            this.active.set(task.task_id, { controller, promise, source });
            activeBySite.set(source, count + 1);
        }
    }
    private async processOutbox() {
        if (!this.options.publishEvent)
            return;
        const rows = claimOutbox(this.db, this.outboxBatchSize);
        for (const row of rows) {
            if (this.stopping)
                return;
            try {
                await this.options.publishEvent(row);
                markOutboxPublished(this.db, String(row.event_id));
            }
            catch (error) {
                this.options.onError?.(error);
                recordOutboxAttempt(this.db, String(row.event_id));
            }
        }
    }
    private async processSubscriptions() {
        const automatic=this.options.subscriptionSettings?.().enabled!==false;
        if(!automatic&&!this.manualSubscriptions.size)return;
        const poll = this.options.subscriptionAdapter?.fetch.bind(this.options.subscriptionAdapter) ?? this.options.pollSubscription;
        if (!poll)
            return;
        const nowMs = Date.now();
        const now = new Date(nowMs).toISOString();
        const hasLeaseCol = this.db.prepare('PRAGMA table_info(subscriptions)').all().some(col => (col as { name?: string }).name === 'lease_until');
        const rows = automatic ? this.db.prepare(
            hasLeaseCol
                ? "SELECT * FROM subscriptions WHERE enabled=1 AND deleted_at IS NULL AND (next_due IS NULL OR next_due<=?) AND (lease_until IS NULL OR lease_until<=?) ORDER BY updated_at LIMIT 50"
                : "SELECT * FROM subscriptions WHERE enabled=1 AND (next_due IS NULL OR next_due<=?) ORDER BY updated_at LIMIT 50"
        ).all(...(hasLeaseCol ? [now, now] : [now])) as unknown as Array<Record<string, unknown>> : [];
        if(this.manualSubscriptions.size){
            // 单独按主键取出请求，避免排在自动检查前 50 项以外的目标无法执行。
            const lookup=this.db.prepare('SELECT * FROM subscriptions WHERE subscription_id=? AND enabled=1 AND version=?');
            for(const [id,version] of this.manualSubscriptions){
                const row=lookup.get(id,version);
                if(!row||row.deleted_at){this.manualSubscriptions.delete(id);continue;}
                if(row.next_due&&String(row.next_due)>now||row.lease_until&&String(row.lease_until)>now)continue;
                if(!rows.some(item=>item.subscription_id===id))rows.push(row);
            }
        }
        if (!rows.length) return;

        // Group by source: per-source serial execution, max 2 sources concurrently
        const bySource = new Map<string, Array<Record<string, unknown>>>();
        for (const row of rows) {
            const src = String(row.source);
            const list = bySource.get(src) ?? [];
            list.push(row);
            bySource.set(src, list);
        }
        const queues = [...bySource.values()];
        let nextQueue = 0;
        const masterController = new AbortController();
        this.subscriptionController = masterController;
        try {
            await Promise.all(Array.from({ length: Math.min(2, queues.length) }, async () => {
                while (nextQueue < queues.length && !this.stopping) {
                    const sourceRows = queues[nextQueue++]!;
                    for (const row of sourceRows) {
                        if (this.stopping || masterController.signal.aborted) break;
                        const subscriptionId = String(row.subscription_id);
                        const manual=this.manualSubscriptions.get(subscriptionId)===Number(row.version);
                        // 同批任务可能跨越隐私切换，只允许明确点选的目标继续。
                        if(!manual&&this.options.subscriptionSettings?.().enabled===false)continue;
                        const controller = new AbortController();
                        const onMasterAbort = () => controller.abort(masterController.signal.reason);
                        masterController.signal.addEventListener('abort', onMasterAbort, { once: true });
                        try {
                            if (hasLeaseCol) {
                                const leaseUntil = new Date(Date.now() + 5 * 60_000).toISOString();
                                const claimed = this.db.prepare("UPDATE subscriptions SET lease_until=? WHERE subscription_id=? AND enabled=1 AND version=? AND (lease_until IS NULL OR lease_until<=?)").run(leaseUntil, subscriptionId, Number(row.version), new Date().toISOString());
                                if (!Number(claimed.changes)) continue;
                            }
                            if(manual)this.manualSubscriptions.delete(subscriptionId);
                            const saved=this.db.prepare('SELECT state_json FROM subscription_scan_state WHERE subscription_id=?').get(subscriptionId);
                            const input={...row,known_ids:this.db.prepare('SELECT content_id FROM subscription_seen WHERE subscription_id=?').all(subscriptionId).map(item=>String(item.content_id)),scan_state:saved?JSON.parse(String(saved.state_json)):undefined};
                            const observed = await abortable<readonly ObservedContent[]|SubscriptionBatch>(() => this.options.subscriptionAdapter ? this.options.subscriptionAdapter.fetch(input, { signal: controller.signal }) : poll(row), controller, this.options.subscriptionTimeoutMs ?? 60000);
                            aborted(controller.signal);
                            const current = this.db.prepare('SELECT version FROM subscriptions WHERE subscription_id=? AND enabled=1').get(subscriptionId) as {
                                version?: number;
                            } | undefined;
                            if (!current || current.version !== row.version)
                                continue;
                            const batch=Array.isArray(observed)?undefined:observed as SubscriptionBatch;
                            if(batch){
                                if(row.context_hash!==batch.context){this.db.prepare('UPDATE subscriptions SET baseline=NULL,context_hash=? WHERE subscription_id=?').run(batch.context??null,subscriptionId);this.db.prepare('DELETE FROM subscription_seen WHERE subscription_id=?').run(subscriptionId);}
                                if(!batch.complete){
                                    this.db.prepare('INSERT INTO subscription_scan_state VALUES(?,?) ON CONFLICT(subscription_id) DO UPDATE SET state_json=excluded.state_json').run(subscriptionId,JSON.stringify({items:batch.items,cursor:batch.cursor,context:batch.context,visited:batch.visited}));
                                    if (hasLeaseCol) this.db.prepare('UPDATE subscriptions SET next_due=?,lease_until=NULL WHERE subscription_id=?').run(new Date(Date.now()+1000).toISOString(),subscriptionId);
                                    else this.db.prepare('UPDATE subscriptions SET next_due=? WHERE subscription_id=?').run(new Date(Date.now()+1000).toISOString(),subscriptionId);
                                    // 同一次检查可能分批翻页，完成或失败后不再放行。
                                    if(manual)this.requestSubscriptionCheck(subscriptionId,Number(row.version));
                                    continue;
                                }
                                this.db.prepare('DELETE FROM subscription_scan_state WHERE subscription_id=?').run(subscriptionId);
                                this.db.prepare('UPDATE subscriptions SET context_hash=? WHERE subscription_id=?').run(batch.context??null,subscriptionId);
                            }
                            checkSubscription(this.db, subscriptionId, batch?batch.items:observed as readonly ObservedContent[]);
                            if (hasLeaseCol) {
                                this.db.prepare('UPDATE subscriptions SET next_due=?,lease_until=NULL WHERE subscription_id=?').run(new Date(Date.now() + this.subscriptionIntervalMs).toISOString(), subscriptionId);
                            } else {
                                this.db.prepare('UPDATE subscriptions SET next_due=? WHERE subscription_id=?').run(new Date(Date.now() + this.subscriptionIntervalMs).toISOString(), subscriptionId);
                            }
                        }
                        catch (error) {
                            if (this.stopping || !this.db.prepare('SELECT 1 FROM subscriptions WHERE subscription_id=?').get(subscriptionId))
                                continue;
                            this.options.onError?.(error);
                            const failures = Number(row.failures ?? 0) + 1;
                            // Exponential backoff aligned with Android: 2 min * 2^(failures-1), capped at 24 hours
                            const delay = Math.min(86_400_000, 120_000 * 2 ** Math.min(Math.max(0, failures - 1), 10));
                            const next = new Date(Date.now() + delay).toISOString();
                            this.db.exec('BEGIN IMMEDIATE');
                            try {
                                const checkedAt = new Date().toISOString();
                                const code = errorCode(error, 'WORKER_ERROR');
                                this.db.prepare('INSERT INTO subscription_checks(subscription_id,checked_at,success,error_code) VALUES(?,?,0,?)').run(subscriptionId, checkedAt, code);
                                if (hasLeaseCol) {
                                    this.db.prepare('UPDATE subscriptions SET failures=?,next_due=?,lease_until=NULL,updated_at=?,version=version+1 WHERE subscription_id=?').run(failures, next, checkedAt, subscriptionId);
                                } else {
                                    this.db.prepare('UPDATE subscriptions SET failures=?,next_due=?,updated_at=?,version=version+1 WHERE subscription_id=?').run(failures, next, checkedAt, subscriptionId);
                                }
                                recordEvent(this.db, 'subscription.updated', 'subscription', subscriptionId, { subscriptionId, kind: 'check', success: false, checkedAt, errorCode: code });
                                this.db.exec('COMMIT');
                            }
                            catch (failure) {
                                this.db.exec('ROLLBACK');
                                throw failure;
                            }
                        }
                        finally {
                            masterController.signal.removeEventListener('abort', onMasterAbort);
                        }
                    }
                }
            }));
        } finally {
            this.subscriptionController = undefined;
        }
    }
    private async runTask(task: PendingTask, lease: TaskLease, controller: AbortController) {
        const heartbeat = setInterval(() => {
            try {
                assertLease(this.db, lease.taskId, lease.leaseOwner, lease.leaseGeneration);
                const now = new Date();
                this.db.prepare('UPDATE task_leases SET heartbeat_at=?,lease_expires_at=? WHERE task_id=? AND lease_owner=? AND lease_generation=?').run(now.toISOString(), new Date(now.getTime() + this.leaseTtlMs).toISOString(), lease.taskId, lease.leaseOwner, lease.leaseGeneration);
            }
            catch (error) {
                controller.abort(error);
            }
        }, Math.max(50, Math.floor(this.leaseTtlMs / 3)));
        try {
            await abortable(async () => {
                if (this.options.processTask)
                    return this.options.processTask(task, lease, controller.signal);
                const row = this.db.prepare('SELECT * FROM download_tasks WHERE task_id=?').get(task.task_id) as Record<string, unknown> | undefined;
                if (!row)
                    throw permanent('LEASE_FENCED');
                const result = await this.options.downloadAdapter!.execute(row, { lease, signal: controller.signal, assertLease: () => { aborted(controller.signal); assertLease(this.db, lease.taskId, lease.leaseOwner, lease.leaseGeneration); } });
                aborted(controller.signal);
                persistDownloadResult(this.db, lease, result);
            }, controller, this.options.taskTimeoutMs ?? (this.db.prepare('SELECT recording_json FROM download_tasks WHERE task_id=?').get(task.task_id)?.recording_json?61*60000:30*60000));
        }
        catch (error) {
            const code = errorCode(error, 'DOWNLOAD_ADAPTER_ERROR');
            if (!this.stopping && !['TASK_CONTROLLED', 'LEASE_FENCED', 'WORKER_STOPPED'].includes(code)) {
                try {
                    persistDownloadResult(this.db, lease, { status: (error as {
                            retryable?: boolean;
                        }).retryable === false ? 'permanent_failure' : 'retryable_failure', failureCode: code });
                }
                catch (failure) {
                    if (errorCode(failure, '') !== 'LEASE_FENCED')
                        throw failure;
                }
                this.options.onError?.(error);
            }
        }
        finally {
            clearInterval(heartbeat);
            resetTransferProgress(this.db,lease);
            this.db.prepare('UPDATE task_leases SET lease_expires_at=? WHERE task_id=? AND lease_owner=? AND lease_generation=?').run(new Date().toISOString(), lease.taskId, lease.leaseOwner, lease.leaseGeneration);
        }
    }
}
function resetTransferProgress(db:DatabaseSync,lease:TaskLease){
    db.exec('BEGIN IMMEDIATE');try{const prior=db.prepare('SELECT t.bytes,t.speed,t.status FROM download_tasks t JOIN task_leases l ON l.task_id=t.task_id WHERE t.task_id=? AND l.lease_owner=? AND l.lease_generation=?').get(lease.taskId,lease.leaseOwner,lease.leaseGeneration) as {bytes:number;speed:number|null;status:string}|undefined;
        if(prior){const bytes=Number((db.prepare("SELECT COALESCE(SUM(bytes),0) AS bytes FROM download_files WHERE task_id=? AND status='completed'").get(lease.taskId) as {bytes:number}).bytes);if(prior.bytes!==bytes||prior.speed!==null){db.prepare('UPDATE download_tasks SET bytes=?,speed=NULL,updated_at=?,version=version+1 WHERE task_id=?').run(bytes,new Date().toISOString(),lease.taskId);recordEvent(db,'download.statusChanged','download',lease.taskId,{taskId:lease.taskId,status:prior.status,bytes,speed:null});}}
        db.exec('COMMIT');
    }catch(error){db.exec('ROLLBACK');throw error;}
}
function recordOutboxAttempt(db: DatabaseSync, eventId: string) { db.prepare('UPDATE event_outbox SET attempts=attempts+1 WHERE event_id=? AND published_at IS NULL').run(eventId); }
async function abortable<T>(action: () => Promise<T> | T, controller: AbortController, timeoutMs: number): Promise<T> {
    aborted(controller.signal);
    let listener: (() => void) | undefined;
    const timer = setTimeout(() => controller.abort(retryable('TIMEOUT')), timeoutMs);
    try {
        return await Promise.race([Promise.resolve().then(action), new Promise<never>((_resolve, reject) => { listener = () => reject(controller.signal.reason ?? permanent('CANCELLED')); controller.signal.addEventListener('abort', listener, { once: true }); })]);
    }
    finally {
        clearTimeout(timer);
        if (listener)
            controller.signal.removeEventListener('abort', listener);
    }
}
export function persistDownloadResult(db: DatabaseSync, lease: TaskLease, result: DownloadResult) {
    if (!['completed', 'retryable_failure', 'permanent_failure'].includes(result.status))
        throw permanent('SOURCE_PROTOCOL_ERROR');
    for (const value of [result.completedCount, result.totalCount, result.bytes])
        if (value !== undefined && (!Number.isSafeInteger(value) || value < 0))
            throw permanent('SOURCE_PROTOCOL_ERROR');
    const now = new Date().toISOString();
    db.exec('BEGIN IMMEDIATE');
    try {
        assertLease(db, lease.taskId, lease.leaseOwner, lease.leaseGeneration);
        const status = result.status === 'completed' ? 'completed' : 'failed';
        db.prepare("UPDATE download_tasks SET status=?,speed=NULL,completed_count=COALESCE(?,completed_count),total_count=COALESCE(?,total_count),bytes=COALESCE(?,(SELECT COALESCE(SUM(bytes),0) FROM download_files WHERE task_id=download_tasks.task_id AND status='completed')),failure_code=?,recoverable=?,updated_at=?,version=version+1 WHERE task_id=?").run(status, result.completedCount ?? null, result.totalCount ?? null, result.bytes ?? null, result.failureCode ?? null, result.status === 'retryable_failure' ? 1 : 0, now, lease.taskId);
        const sequence = Number((db.prepare('SELECT COALESCE(MAX(sequence),0)+1 AS next FROM domain_events').get() as {
            next: number;
        }).next);
        const eventVersion = Number((db.prepare('SELECT COALESCE(MAX(event_version),0)+1 AS next FROM domain_events WHERE aggregate_type=? AND aggregate_id=?').get('download', lease.taskId) as {
            next: number;
        }).next);
        appendOutboxEventInTransaction(db, { eventId: randomUUID(), sequence, eventType: 'download.statusChanged', aggregateType: 'download', aggregateId: lease.taskId, aggregateVersion: Number((db.prepare('SELECT version FROM download_tasks WHERE task_id=?').get(lease.taskId) as {
                version: number;
            }).version), eventVersion, payload: { taskId: lease.taskId, status, failureCode: result.failureCode ?? null } });
        db.exec('COMMIT');
    }
    catch (error) {
        try {
            db.exec('ROLLBACK');
        }
        catch { }
        throw error;
    }
}
