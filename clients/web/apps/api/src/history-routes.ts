import { createHash } from 'node:crypto';
import type { FastifyInstance, FastifyReply, FastifyRequest } from 'fastify';
import type { AppDatabase } from './database.js';
import type { SourceCatalog } from './catalog.js';
import type { WebDaemon } from './daemon.js';
import {
  bad, bodyObject, canonicalJson, categoryScope, ensureWork, finiteNumber, integer, nextCursor,
  pageArgs, queryObject, requestKey, sourceKey, stringValue, type Query, type Row,
} from './route-contract.js';

interface HistoryContext {
  db: AppDatabase;
  daemon: WebDaemon;
  catalog?: SourceCatalog;
  sessionId: (request: FastifyRequest) => string;
  readSetting: (key: string) => unknown;
}

export function registerHistoryRoutes(
  router: FastifyInstance, {db, daemon, catalog, sessionId, readSetting}: HistoryContext,
) {
  const saveHistory = async (request: FastifyRequest, reply: FastifyReply) => {
      const params = request.params as Query;
      const body = bodyObject(request.body);
      if (readSetting('incognito') === true || (body.authorEpoch!==undefined && body.authorEpoch!==String(readSetting('__authorPrivacyGeneration')??0))) return {saved:false,reason:'INCOGNITO',requestId:request.id};
      const source = sourceKey(params.source ?? body.source);
      const workId = stringValue(params.workId ?? body.workId, 'workId', 512);
      const work = ensureWork(db, source, workId);
      if (work.category === 'live') return {saved:false,reason:'LIVE',requestId:request.id};
      const chapter = params.chapterId ?? body.chapterId;
      if (body.comicFinished !== undefined && typeof body.comicFinished !== 'boolean') throw bad('comicFinished is invalid');
      const input = {
          source, workId,
          chapterId: chapter == null ? null : stringValue(chapter, 'chapterId',512),
          chapterTitle: body.chapterTitle == null ? null : stringValue(body.chapterTitle, 'chapterTitle',512),
          page: body.page == null ? null : integer(body.page,'page'),
          ...(body.comicFinished === undefined ? {} : {comicFinished: body.comicFinished}),
          pageCount: body.pageCount == null ? null : integer(body.pageCount,'pageCount',1),
          position: body.position == null ? null : finiteNumber(body.position,'position'),
          duration: body.duration === undefined ? null : finiteNumber(body.duration,'duration',0,31536000),
          textOffset: body.textOffset == null ? null : integer(body.textOffset,'textOffset',0,2000000),
          version: body.version === undefined ? undefined : integer(body.version,'version',1),
      };
      const fingerprint = createHash('sha256').update(canonicalJson(input)).digest('hex');
      return daemon.forward(request,reply,'history',{...input,requestKey:requestKey(request,body),requestId:request.id,fingerprint});
  };
  router.get('/history', async (request) => {
    const query=queryObject(request),{limit,offset}=pageArgs(request);
    if(query.resume!==undefined&&query.resume!=='true'&&query.resume!=='false')throw bad('resume is invalid');
    if(query.uniqueWorks!==undefined&&query.uniqueWorks!=='true'&&query.uniqueWorks!=='false')throw bad('uniqueWorks is invalid');
    const resume=query.resume==='true',uniqueWorks=query.uniqueWorks==='true',categories=categoryScope(query);
    if(resume&&categories!==undefined)throw bad('resume cannot be combined with category filters');
    if(resume&&uniqueWorks)throw bad('resume cannot be combined with uniqueWorks');
    const source=query.source===undefined?undefined:sourceKey(query.source),workId=query.workId===undefined?undefined:stringValue(query.workId,'workId',512);
    if(resume&&(!source||!workId)||!resume&&(source!==undefined||workId!==undefined))throw bad('source and workId require resume=true');
    const join=resume?'JOIN':'LEFT JOIN';
    const where=resume?" WHERE h.source=? AND h.work_id=? AND h.chapter_id IS NOT NULL AND h.chapter_id<>'' AND (c.node_type IS NULL OR c.node_type NOT IN ('directory','other'))":categories===undefined?'':categories.length?' WHERE w.category IN ('+categories.map(()=>'?').join(',')+')':' WHERE 0';
    const workJoin=categories===undefined?'LEFT JOIN works w ON w.source=h.source AND w.work_id=h.work_id ':'JOIN works w ON w.source=h.source AND w.work_id=h.work_id ';
    const columns='h.*,COALESCE(h.chapter_title,c.title) AS resolved_chapter_title,c.node_type,c.duration,c.read_state,w.title AS work_title,w.cover AS work_cover,w.media_kind AS work_media_kind,w.category AS work_category,w.metadata_json AS work_metadata_json';
    const from=' FROM history h '+workJoin+join+' chapters c ON c.source=h.source AND c.work_id=h.work_id AND c.chapter_id=h.chapter_id'+where;
    const sql=uniqueWorks?'SELECT * FROM (SELECT '+columns+',ROW_NUMBER() OVER (PARTITION BY h.source,h.work_id ORDER BY h.updated_at DESC,h.rowid DESC) AS work_rank'+from+') WHERE work_rank=1 ORDER BY updated_at DESC LIMIT ? OFFSET ?':'SELECT '+columns+from+' ORDER BY h.updated_at DESC LIMIT ? OFFSET ?';
    const rows=db.db.prepare(sql).all(...(resume?[source!,workId!]:categories??[]),limit,offset) as unknown as Row[];
    const sid=sessionId(request);
    return {items:rows.map(row=>{const wMeta=row.work_metadata_json?JSON.parse(String(row.work_metadata_json)) as Row:{};const presented=catalog&&row.work_title?catalog.presentWork({source:row.source,workId:row.work_id,cover:row.work_cover,coverAvailable:wMeta.coverAvailable,presentation:wMeta.presentation},sid):{};return {source:row.source,workId:row.work_id,workTitle:row.work_title??null,interactionAvailable:wMeta.interactionAvailable,mediaKind:row.work_media_kind??null,category:row.work_category??null,coverAuthorization:(presented as Row).coverAuthorization,coverBlurred:wMeta.coverBlurred===true,chapterId:row.chapter_id??null,chapterTitle:row.resolved_chapter_title??null,nodeType:row.node_type??null,page:row.page??null,pageCount:row.page_count??null,position:row.position??null,duration:row.duration??null,readState:row.read_state??null,updatedAt:row.updated_at};}),page:{limit,nextCursor:nextCursor(offset,rows.length,limit)},requestId:request.id};
  });
  router.patch('/history/:source/:workId/:chapterId', saveHistory);
  router.post('/history', saveHistory);
}
