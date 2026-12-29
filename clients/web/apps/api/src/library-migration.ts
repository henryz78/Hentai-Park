import { randomUUID } from 'node:crypto';
import { workCollectionResourceKey } from '@hentai-park/domain-model';
import { AppDatabase, listedChapter } from './database.js';
import { HttpError, conflict, notFound, sqlValue, type Row } from './route-contract.js';

function migrationTitle(value: unknown): string {
    const title = String(value ?? '').toLowerCase();
    return title.replace(/[\s\p{P}\p{S}]+/gu,
        (separator, index: number) => /\p{N}$/u.test(title.slice(0,index)) &&
            /^\p{N}/u.test(title.slice(index + separator.length)) ? separator : '');
}
function migrationHasProgress(row: Row): boolean { return row.read_state !== 'unread' || row.page_progress !== null && row.page_progress !== undefined || row.video_position !== null && row.video_position !== undefined || row.text_offset !== null && row.text_offset !== undefined || row.progress_updated_at !== null && row.progress_updated_at !== undefined; }
export function migrateLibraryRows(db: AppDatabase, from: { source: string; workId: string }, to: { source: string; workId: string }, options: { categories: boolean; progress: boolean; removeOld: boolean }) {
    if (from.source === to.source) throw conflict('Choose a different site for migration');
    const sourceWork = db.db.prepare('SELECT * FROM works WHERE source=? AND work_id=?').get(from.source, from.workId) as Row | undefined;
    const targetWork = db.db.prepare('SELECT * FROM works WHERE source=? AND work_id=?').get(to.source, to.workId) as Row | undefined;
    const original = db.db.prepare('SELECT * FROM work_collections WHERE source=? AND work_id=?').get(from.source, from.workId) as Row | undefined;
    if (!sourceWork || !targetWork || !original || Number(original.favorite) !== 1) throw notFound('Favorite work not found');
    if (sourceWork.media_kind !== targetWork.media_kind || JSON.parse(String(targetWork.capability_json ?? '{}')).metadataOnly === true) throw new HttpError(422, 'UNSUPPORTED', 'Target work cannot receive this migration', 'source');
    const targetCollection = db.db.prepare('SELECT * FROM work_collections WHERE source=? AND work_id=?').get(to.source, to.workId) as Row | undefined;
    const sourceCategories = JSON.parse(String(original.category_ids_json ?? '[]')) as string[];
    const targetCategories = JSON.parse(String(targetCollection?.category_ids_json ?? '[]')) as string[];
    const categories = [...new Set(options.categories ? [...targetCategories, ...sourceCategories] : targetCategories)];
    const now = new Date().toISOString();
    const targetKey = workCollectionResourceKey({ source: to.source, id: to.workId });
    db.db.prepare('INSERT INTO work_collections(source,work_id,favorite,favorited_at,category_ids_json,updated_at,resource_key) VALUES(?,?,1,?,?,?,?) ON CONFLICT(source,work_id) DO UPDATE SET favorite=1,favorited_at=COALESCE(work_collections.favorited_at,excluded.favorited_at),category_ids_json=excluded.category_ids_json,updated_at=excluded.updated_at,version=work_collections.version+1').run(to.source, to.workId, now, JSON.stringify(categories), now, targetKey);
    const oldChapters = db.db.prepare('SELECT * FROM chapters WHERE source=? AND work_id=?').all(from.source, from.workId) as Row[];
    const newChapters = db.db.prepare(`SELECT * FROM chapters WHERE source=? AND work_id=? AND ${listedChapter} AND coalesce(node_type,'') <> 'other'`).all(to.source, to.workId) as Row[];
    const oldNotes = options.progress ? db.db.prepare('SELECT * FROM novel_notes WHERE source=? AND work_id=?').all(from.source, from.workId) as Row[] : [];
    const noteChapterIds = new Set(oldNotes.map(note => String(note.chapter_id)));
    if (oldChapters.some(row => row.node_type === 'directory') || newChapters.some(row => row.node_type === 'directory')) throw new HttpError(422, 'UNSUPPORTED', 'Directory chapters must be loaded before migration', 'source');
    const uniqueTitles = (rows: Row[]) => {
        const titles = new Map<string, Row | null>();
        for (const row of rows) {
            const title = migrationTitle(row.title);
            if (title) titles.set(title, titles.has(title) ? null : row);
        }
        return titles;
    };
    const targets = uniqueTitles(newChapters);
    const matched = new Map<string, Row>();
    for (const [title, old] of uniqueTitles(oldChapters)) {
        const target = targets.get(title);
        if (old && target) matched.set(String(old.chapter_id), target);
    }
    let unmatched = 0;
    for (const old of oldChapters) {
        const id = String(old.chapter_id);
        if (!options.progress || !(migrationHasProgress(old) || noteChapterIds.has(id))) {
            matched.delete(id);
            continue;
        }
        const target = matched.get(id);
        if (!target) { unmatched++; continue; }
        // Keep the entire latest snapshot, including deliberate rewinds and unread resets.
        if (!migrationHasProgress(old) || (migrationHasProgress(target) &&
            String(old.progress_updated_at ?? '') <= String(target.progress_updated_at ?? ''))) continue;
        db.db.prepare('UPDATE chapters SET read_state=?,page_progress=?,video_position=?,duration=?,text_offset=?,progress_updated_at=?,version=version+1 WHERE source=? AND work_id=? AND chapter_id=?')
            .run(String(old.read_state), sqlValue(old.page_progress), sqlValue(old.video_position),
                sqlValue(old.duration ?? target.duration), sqlValue(old.text_offset), sqlValue(old.progress_updated_at),
                to.source, to.workId, String(target.chapter_id));
    }
    if (options.progress) {
        const oldHistory = db.db.prepare('SELECT * FROM history WHERE source=? AND work_id=?').all(from.source, from.workId) as Row[];
        for (const history of oldHistory) {
            const target = history.chapter_id === null || history.chapter_id === undefined ? undefined : matched.get(String(history.chapter_id));
            if (history.chapter_id !== null && history.chapter_id !== undefined && !target) continue;
            if (target && String(target.progress_updated_at ?? '') >= String(history.updated_at)) continue;
            const chapterId = target ? String(target.chapter_id) : null, scopeKey = JSON.stringify([to.source, to.workId, chapterId]);
            const current = db.db.prepare('SELECT updated_at FROM history WHERE scope_key=?').get(scopeKey) as Row | undefined;
            if (!current || String(history.updated_at) > String(current.updated_at)) db.db.prepare('INSERT INTO history(source,work_id,chapter_id,chapter_title,page,page_count,position,updated_at,scope_key) VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(scope_key) DO UPDATE SET chapter_title=excluded.chapter_title,page=excluded.page,page_count=excluded.page_count,position=excluded.position,updated_at=excluded.updated_at').run(to.source, to.workId, chapterId, sqlValue(history.chapter_title ?? null), sqlValue(history.page ?? null), sqlValue(history.page_count ?? null), sqlValue(history.position ?? null), String(history.updated_at), scopeKey);
        }
        for (const note of oldNotes) {
            const target = matched.get(String(note.chapter_id)); if (!target) continue;
            const exists = db.db.prepare('SELECT 1 FROM novel_notes WHERE source=? AND work_id=? AND chapter_id=? AND offset=? AND end_offset=? AND note=?').get(to.source, to.workId, String(target.chapter_id), sqlValue(note.offset), sqlValue(note.end_offset), sqlValue(note.note));
            if (!exists) db.db.prepare('INSERT INTO novel_notes(id,source,work_id,chapter_id,offset,end_offset,quote,note,bookmark,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)').run(randomUUID(), to.source, to.workId, String(target.chapter_id), sqlValue(note.offset), sqlValue(note.end_offset), String(note.quote ?? ''), String(note.note ?? ''), sqlValue(note.bookmark), String(note.updated_at ?? now));
        }
    }
    const metadata = JSON.parse(String(targetWork.metadata_json ?? '{}'));
    const complete = metadata.chaptersComplete !== false &&
        (!metadata.voiceRoot || metadata.voiceDirectoryComplete === true);
    const removed = options.removeOld && complete && (!options.progress || unmatched === 0);
    if (removed) db.db.prepare('UPDATE work_collections SET favorite=0,favorited_at=NULL,updated_at=?,version=version+1 WHERE source=? AND work_id=?').run(now, from.source, from.workId);
    return { matched: matched.size, unmatched, removed, categories };
}
