// Common validation and transaction boundaries shared by API route registrars.
import { createHash, randomUUID } from 'node:crypto';
import type { FastifyReply, FastifyRequest } from 'fastify';
import type { AggregateType, EventType } from '@hentai-park/domain-model';
import { isSourceKey, sourceContract } from '@hentai-park/source-contract';
import type { AppDatabase } from './database.js';

export type Row = Record<string, unknown>;
export type Query = Record<string, unknown>;
export function canonicalJson(value:unknown):string {if(Array.isArray(value))return '['+value.map(canonicalJson).join(',')+']';if(value&&typeof value==='object')return '{'+Object.entries(value).filter(([,item])=>item!==undefined).sort(([a],[b])=>a.localeCompare(b)).map(([key,item])=>JSON.stringify(key)+':'+canonicalJson(item)).join(',')+'}';return JSON.stringify(value)??'null';}
export class HttpError extends Error {
    readonly statusCode: number;
    readonly code: string;
    readonly retryable: boolean;
    readonly causeCategory: string;
    readonly details?: unknown;
    constructor(statusCode: number, code: string, message: string, causeCategory = 'validation', retryable = false, details?: unknown) {
        super(message);
        this.statusCode = statusCode;
        this.code = code;
        this.retryable = retryable;
        this.causeCategory = causeCategory;
        this.details = details;
    }
}
export const bad = (message: string, details?: unknown) => new HttpError(400, 'BAD_REQUEST', message, 'validation', false, details);
export const notFound = (message: string) => new HttpError(404, 'NOT_FOUND', message, 'not_found');
export const conflict = (message: string, details?: unknown) => new HttpError(409, 'CONFLICT', message, 'conflict', false, details);
export const unavailable = (message: string) => new HttpError(503, 'SOURCE_HOST_UNAVAILABLE', message, 'source', true);
export const CONTROL = /[\u0000-\u001f\u007f]/;
export function stringValue(value: unknown, field: string, max = 256): string { if (typeof value !== 'string' || value.length === 0 || value.length > max || CONTROL.test(value))
    throw bad(`${field} is invalid`); return value; }
export function identifier(value: unknown, field: string, max = 128): string { const result = stringValue(value, field, max); if (!/^[A-Za-z0-9_][A-Za-z0-9._:-]*$/.test(result) || /^(?:https?:)?\/\//i.test(result) || /^[A-Za-z][A-Za-z0-9+.-]*:/.test(result))
    throw bad(`${field} is invalid`); return result; }
export function sourceKey(value: unknown, field = 'source'): string { const result = stringValue(value, field, 100); if (!isSourceKey(result))
    throw bad(`${field} is invalid`); return result; }
export function bodyObject(value: unknown, allowEmpty = false): Row { if (value === undefined && allowEmpty)
    return {}; if (!value || typeof value !== 'object' || Array.isArray(value))
    throw bad('Body must be an object'); return value as Row; }
export function boolValue(value: unknown, field: string, fallback?: boolean): boolean { if (value === undefined && fallback !== undefined)
    return fallback; if (typeof value !== 'boolean')
    throw bad(`${field} is invalid`); return value; }
export function finiteNumber(value: unknown, field: string, min = 0, max = Number.MAX_SAFE_INTEGER): number { const result = typeof value === 'number' ? value : typeof value === 'string' && value.trim() !== '' ? Number(value) : NaN; if (!Number.isFinite(result) || result < min || result > max)
    throw bad(`${field} is invalid`); return result; }
export function integer(value: unknown, field: string, min = 0, max = Number.MAX_SAFE_INTEGER): number { const result = finiteNumber(value, field, min, max); if (!Number.isSafeInteger(result))
    throw bad(`${field} is invalid`); return result; }
export function requestKey(request: FastifyRequest, body: Row): string { return stringValue(body.requestKey ?? request.headers['idempotency-key'], 'requestKey', 256); }
export function queryObject(request: FastifyRequest): Query { return (request.query && typeof request.query === 'object' ? request.query : {}) as Query; }
const CONTENT_CATEGORIES=sourceContract.categories;
export function categoryScope(query:Query):string[]|undefined {
    let categories:string[]|undefined;
    if(query.categories!==undefined){
        if(typeof query.categories!=='string'||query.categories.length>512)throw bad('categories is invalid');
        categories=query.categories===''?[]:[...new Set(query.categories.split(','))];
        if(categories.some(value=>!CONTENT_CATEGORIES.includes(value as never)))throw bad('categories is invalid');
    }
    if(query.category!==undefined){
        const category=stringValue(query.category,'category',64);if(!CONTENT_CATEGORIES.includes(category as never))throw bad('category is invalid');
        categories=categories===undefined?[category]:categories.filter(value=>value===category);
    }
    return categories;
}
export function pageArgs(request: FastifyRequest, defaults = 50): {
    limit: number;
    offset: number;
} { const query = queryObject(request); const limit = query.limit === undefined ? defaults : integer(query.limit, 'limit', 1, 200); const cursor = query.cursor; if (cursor === undefined || cursor === null || cursor === '')
    return { limit, offset: 0 }; if (typeof cursor !== 'string' || cursor.length > 256 || !/^[A-Za-z0-9_-]+$/.test(cursor))
    throw bad('cursor is invalid'); const decoded=Buffer.from(cursor,'base64url').toString('utf8');const offset=Number(decoded);if(!/^(0|[1-9][0-9]*)$/.test(decoded)||Buffer.from(decoded).toString('base64url')!==cursor||!Number.isSafeInteger(offset)||offset<0)
    throw bad('cursor is invalid'); return { limit, offset }; }
export function nextCursor(offset: number, count: number, limit: number): string | null { return count === limit ? Buffer.from(String(offset + count)).toString('base64url') : null; }
export function appendEvent(db: AppDatabase, eventType: EventType, aggregateType: AggregateType, aggregateId: string, payload: unknown): string { const sequence = Number((db.db.prepare('SELECT COALESCE(MAX(sequence),0)+1 AS value FROM domain_events').get() as Row).value); const eventVersion = Number((db.db.prepare('SELECT COALESCE(MAX(event_version),0)+1 AS value FROM domain_events WHERE aggregate_type=? AND aggregate_id=?').get(aggregateType, aggregateId) as Row).value); const info=payload&&typeof payload==='object'?payload as Row:{};const row=aggregateType==='download'?db.db.prepare('SELECT version FROM download_tasks WHERE task_id=?').get(aggregateId):aggregateType==='collection'?db.db.prepare('SELECT version FROM work_collections WHERE resource_key=?').get(aggregateId):aggregateType==='subscription'?db.db.prepare('SELECT version FROM subscriptions WHERE subscription_id=?').get(aggregateId):aggregateType==='chapter'&&info.chapterId?db.db.prepare('SELECT version FROM chapters WHERE source=? AND work_id=? AND chapter_id=?').get(String(info.source),String(info.workId),String(info.chapterId)):aggregateType==='account'&&aggregateId==='app'?db.db.prepare("SELECT CAST(value_json AS INTEGER) AS version FROM app_settings WHERE key='__version'").get():undefined;const aggregateVersion=Number(row?.version??eventVersion);const eventId = randomUUID(); const now = new Date().toISOString(); db.db.prepare('INSERT INTO domain_events(event_id,sequence,event_type,aggregate_type,aggregate_id,aggregate_version,event_version,created_at,payload_json) VALUES(?,?,?,?,?,?,?,?,?)').run(eventId, sequence, eventType, aggregateType, aggregateId, aggregateVersion, eventVersion, now, JSON.stringify(payload)); db.db.prepare('INSERT INTO event_outbox(event_id) VALUES(?)').run(eventId); return eventId; }
export function idempotent<T>(db: AppDatabase, request: FastifyRequest, reply: FastifyReply, operation: string, body: Row, input: unknown, action: () => T, status = 200): T { const key = requestKey(request, body); const fingerprint = createHash('sha256').update(canonicalJson(input)).digest('hex'); db.db.exec('BEGIN IMMEDIATE'); try {
    const prior = db.db.prepare('SELECT request_fingerprint AS fingerprint,response_status AS status,response_json AS body FROM idempotency_records WHERE operation=? AND request_key=?').get(operation, key) as Row | undefined;
    if (prior) {
        if (prior.fingerprint !== fingerprint)
            throw conflict('Idempotency key reused with different request');
        db.db.exec('COMMIT');
        return reply.status(Number(prior.status)).send(JSON.parse(String(prior.body))) as T;
    }
    const result = action();
    db.db.prepare('INSERT INTO idempotency_records(operation,request_key,request_fingerprint,response_status,response_json,created_at) VALUES(?,?,?,?,?,?)').run(operation, key, fingerprint, status, JSON.stringify(result), new Date().toISOString());
    db.db.exec('COMMIT');
    reply.status(status);
    return result;
}
catch (error) {
    try {
        db.db.exec('ROLLBACK');
    }
    catch { /* already rolled back */ }
    throw error;
} }
export function ensureSource(db: AppDatabase, source: string): Row { const row = db.db.prepare('SELECT source,manifest_json,enabled,updated_at FROM source_registry WHERE source=?').get(source) as Row | undefined; if (!row)
    throw notFound('Source not found'); return row; }
export function ensureWork(db: AppDatabase, source: string, workId: string): Row { const row = db.db.prepare('SELECT * FROM works WHERE source=? AND work_id=?').get(source, workId) as Row | undefined; if (!row)
    throw notFound('Work not found'); return row; }

export function sqlValue(value: unknown): string | number | null { return value === null || value === undefined ? null : typeof value === 'string' || typeof value === 'number' ? value : JSON.stringify(value); }
