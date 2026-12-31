import type {FastifyInstance,FastifyRequest} from 'fastify';
import type {SourceCatalog} from './catalog.js';
import type {SearchSuggestions} from './search-suggestions.js';
import {contentError,contentObject,contentText} from './content-model.js';
import type {MediaProxy} from './media.js';
type Row=Record<string,unknown>;
export interface ContentRouteOptions {visible?:(rows:Row[])=>Row[];sessionId:(request:FastifyRequest)=>string;signal?:(request:FastifyRequest)=>AbortSignal|undefined;media?:MediaProxy;isBlocked?:(row:Record<string,unknown>)=>boolean;allowLoopbackAi?:boolean;}
/** Registers authenticated product operations; global instance session/CSRF hooks remain authoritative. */
export function registerContentRoutes(app:FastifyInstance,catalog:SourceCatalog,options:ContentRouteOptions & {suggestions: SearchSuggestions}){
 const p=(request:FastifyRequest)=>contentObject(request.params),q=(request:FastifyRequest)=>contentObject(request.query??{}),s=(request:FastifyRequest)=>options.signal?.(request);
 const source=(request:FastifyRequest)=>contentText(p(request).source,100),id=(request:FastifyRequest)=>contentText(p(request).workId,512);
 const page=(value:unknown)=>{const number=value===undefined?1:Number(value);if(!Number.isSafeInteger(number)||number<1||number>100000)throw contentError('BAD_REQUEST',400);return number;};
 const payload=(request:FastifyRequest)=>{const body=contentObject(request.body??{});if(Buffer.byteLength(JSON.stringify(body))>128000)throw contentError('BAD_REQUEST',400);return body;};
 const markPost=(row:Row)=>({...row,blocked:options.isBlocked?.(row)??false,media:(Array.isArray(row.media)?row.media:[]).map(value=>{const item=contentObject(value);return {...item,hiddenByPreferences:options.isBlocked?.({source:row.source,previewOnly:item.previewOnly})??false};})});
 const params=(request:FastifyRequest)=>{const query=q(request);let context:Row={};if(query.context!==undefined){try{context=contentObject(JSON.parse(contentText(query.context,16000)));}catch{throw contentError('BAD_REQUEST',400);}}return {page:page(query.page),...(query.cursor===undefined?{}:{cursor:contentText(query.cursor,16384)}),...(query.parentId===undefined?{}:{parentId:contentText(query.parentId,512)}),...(query.sort===undefined?{}:{sort:contentText(query.sort,128)}),context};};
 app.get('/api/v1/suggestions', async request => {
   const query = q(request);
   const keyword = contentText(query.keyword ?? query.query ?? '', 512, true);
   const category = query.category === undefined ? undefined : contentText(query.category, 100);
   const sources = query.sources === undefined ? undefined : contentText(query.sources, 16000, true);
   return {...await options.suggestions.aggregate(keyword, sources, category, s(request)), requestId: request.id};
 });
 app.get('/api/v1/sources/:source/suggestions', async request => {
   const query = q(request);
   return {...await options.suggestions.single(source(request), contentText(query.keyword, 512),
     query.aggregate === 'true', s(request)), requestId: request.id};
 });
 app.post('/api/v1/sources/:source/random',async request=>({...await catalog.random(source(request),contentObject(payload(request).filters??{}),options.sessionId(request),s(request)),requestId:request.id}));
 // 只接收明确提交的昵称、UID 或作者链接，不把查询放进请求路径或聚合联想。
 app.post('/api/v1/sources/:source/authors', async request => {
   const body = payload(request);
   if ((body.url === undefined) === (body.keyword === undefined)) throw contentError('BAD_REQUEST', 400);
   const input = body.url !== undefined
     ? {url: contentText(body.url, 4096), page: 1}
     : {keyword: contentText(body.keyword, 512).trim(), page: page(body.page)};
   if (input.keyword === '') throw contentError('BAD_REQUEST', 400);
   return {...await catalog.searchAuthors(source(request), input, options.sessionId(request), s(request)), requestId: request.id};
 });
 app.post('/api/v1/search/resolve', async request => {
   const body = payload(request);
   const site = body.source === undefined ? undefined : contentText(body.source, 100);
   const scope = body.automatic === undefined ? undefined : contentObject(body.automatic);
   const eligible = scope && options.suggestions.automaticScope(site,
     scope.sources === undefined ? undefined : contentText(scope.sources, 16000, true),
     scope.category === undefined ? undefined : contentText(scope.category, 100));
   return {...await catalog.resolveInput(contentText(body.input, 4096), site, s(request), eligible), requestId: request.id};
 });
 if(options.media)app.post('/api/v1/media/:token/renew',async request=>({...await options.media!.renew(contentText(p(request).token,128),options.sessionId(request),s(request)),requestId:request.id}));
 app.get('/api/v1/works/:source/:workId/content',async request=>({...catalog.contentDetails(source(request),id(request),options.sessionId(request)),requestId:request.id}));
 app.get('/api/v1/works/:source/:workId/navigation/:chapterId',async request=>({...catalog.readingNavigation(source(request),id(request),contentText(p(request).chapterId,512),q(request).cursor===undefined?undefined:contentText(q(request).cursor,16),q(request).offline==='true'),requestId:request.id}));
 app.get('/api/v1/works/:source/:workId/comments',async request=>({...await catalog.comments(source(request),id(request),params(request),options.sessionId(request),s(request)),requestId:request.id}));
 app.get('/api/v1/works/:source/:workId/danmaku', async request => {
   const episodeId = contentText(q(request).episodeId, 512);
   const result = contentObject(await catalog.invoke(source(request),'danmaku',{id:id(request), request:{episodeId,context:{}}},s(request)));
   return {items:result.items, requestId:request.id};
 });
 app.get('/api/v1/sources/:source/favorite-folders', async request => {
   const rows = await catalog.invoke(source(request),'favoriteFolders',{},s(request));
   if (!Array.isArray(rows) || rows.length > 1000) throw contentError('PARSE',502);
   return {items:rows.map(row => ({id:contentText(row.id,512),name:contentText(row.name,512)})),requestId:request.id};
 });
 app.get('/api/v1/sources/:source/favorites', async request => {
   const key=source(request), query=q(request);
   const input={...params(request), ...(query.folder === undefined ? {} : {folder:contentText(query.folder,512)})};
   const result=contentObject(await catalog.invoke(key,'favorites',input,s(request)));
   if (!Array.isArray(result.items) || result.items.length > 1000) throw contentError('PARSE',502);
   const items=result.items.map(row => catalog.presentWork(catalog.persistWork(key,row),options.sessionId(request)));
   return {items:options.visible?.(items) ?? items, hasNext:result.hasNext===true,
     cursor:result.cursor==null ? undefined : contentText(result.cursor,16384), requestId:request.id};
 });
 app.get('/api/v1/works/:source/:workId/related', async request => {
   const result = await catalog.related(source(request), id(request), params(request), options.sessionId(request), s(request));
   return {...result, items: options.visible?.(result.items) ?? result.items, requestId: request.id};
 });
 app.get('/api/v1/works/:source/:workId/thumbnails',async request=>({...await catalog.thumbnails(source(request),id(request),page(q(request).page),options.sessionId(request),s(request)),requestId:request.id}));
 app.get('/api/v1/works/:source/:workId/magnets',async request=>({...await catalog.magnets(source(request),id(request),s(request)),requestId:request.id}));
 app.get('/api/v1/works/:source/:workId/interaction',async request=>({...await catalog.interact(source(request),id(request),{},s(request)),requestId:request.id}));
 app.post('/api/v1/works/:source/:workId/interaction',async request=>{const body=payload(request);if(body.confirmed!==true)throw contentError('CONFIRM_REQUIRED',409);return {...await catalog.interact(source(request),id(request),contentObject(body.request),s(request)),requestId:request.id};});
 app.get('/api/v1/works/:source/:workId/media-choices/:chapterId',async request=>({...await catalog.mediaChoices(source(request),id(request),contentText(p(request).chapterId,512),options.sessionId(request),s(request)),requestId:request.id}));
 app.post('/api/v1/channels/:source/normalize',async request=>{const body=payload(request);return {...await catalog.channelNormalize(source(request),contentText(body.input,4096),body.resolve===true,s(request)),requestId:request.id};});
 app.get('/api/v1/channels/:source/targets',async request=>{const query=q(request);return {...await catalog.channelTargets(source(request),{mode:'page',...(query.kind===undefined?{}:{kind:contentText(query.kind,128)}),...(query.query===undefined?{}:{query:contentText(query.query,512,true)}),...(query.cursor===undefined?{}:{cursor:contentText(query.cursor,16384)})},s(request)),requestId:request.id};});
 app.get('/api/v1/channels/:source/saved',async request=>({...catalog.savedChannels(source(request)),requestId:request.id}));
 app.post('/api/v1/channels/:source/saved',async request=>{const body=payload(request);if(!Number.isSafeInteger(body.version)||Number(body.version)<0)throw contentError('BAD_REQUEST',400);return {...await catalog.saveChannel(source(request),contentText(body.input,4096),Number(body.version),s(request)),requestId:request.id};});
 app.delete('/api/v1/channels/:source/saved',async request=>{const body=payload(request);if(!Number.isSafeInteger(body.version)||Number(body.version)<0)throw contentError('BAD_REQUEST',400);return {...catalog.removeChannel(source(request),contentText(body.id,4096),Number(body.version)),requestId:request.id};});
 app.get('/api/v1/channels/:source/posts',async request=>{const query=q(request),result=await catalog.channelPosts(source(request),contentText(query.target,4096),{page:page(query.page),...(query.cursor===undefined?{}:{cursor:contentText(query.cursor,16384)})},options.sessionId(request),s(request));return {...result,items:result.items.map(markPost),requestId:request.id};});
 app.get('/api/v1/posts/:source/:workId',async request=>({...markPost(await catalog.freshPost(source(request),id(request),options.sessionId(request),s(request))),requestId:request.id}));
 app.get('/api/v1/posts/:source/:workId/media/:mediaId',async request=>({...await catalog.postMedia(source(request),id(request),contentText(p(request).mediaId,512),options.sessionId(request),s(request)),requestId:request.id}));
}
