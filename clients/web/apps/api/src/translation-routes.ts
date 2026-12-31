import {createHash} from 'node:crypto';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import type {FastifyInstance,FastifyRequest} from 'fastify';
import type {DatabaseSync} from 'node:sqlite';
import {NetworkBroker, type NetworkRequest, type NetworkResponse} from '@hentai-park/source-host';
import type {PluginManifest} from '@hentai-park/source-contract';
import {tagLocales,storeTagPack} from './tag-packs.js';
import {TagPackRepository} from './tag-repository.js';
import {languages} from '@hentai-park/domain-model';
type Row=Record<string,unknown>;
const locales=tagLocales;
const targetCode=(locale:string)=>languages[locale as keyof typeof languages]?.translationId??locale;
let tsMapCache:Map<string,string>|undefined;
function traditionalToSimplified(text:string):string{
  if(!tsMapCache){
    const map=new Map<string,string>();
    const candidates=[
      new URL('../../../../assets/search/TSCharacters.txt',import.meta.url),
      new URL('../../../../../assets/search/TSCharacters.txt',import.meta.url),
      new URL('../../../assets/search/TSCharacters.txt',import.meta.url),
    ];
    for(const candidate of candidates){
      try{
        const raw=readFileSync(fileURLToPath(candidate),'utf8');
        for(const line of raw.split(/\r?\n/)){
          if(!line||line.startsWith('#'))continue;
          const tab=line.indexOf('\t');
          if(tab<=0)continue;
          const key=line.slice(0,tab);
          const value=line.slice(tab+1).trim().split(/\s+/)[0];
          if(key&&value)map.set(key,value);
        }
        break;
      }catch{}
    }
    tsMapCache=map;
  }
  if(!tsMapCache.size)return text;
  let out='';
  for(const ch of text)out+=tsMapCache.get(ch)??ch;
  return out;
}
const fail=(code:string,statusCode=400)=>Object.assign(new Error(code),{code,statusCode,publicError:true,causeCategory:['NETWORK','RATE_LIMITED'].includes(code)?'network':'validation',retryable:['NETWORK','RATE_LIMITED'].includes(code)});
const rpc = 'MkEWBc';
const webUrl = 'https://translate.google.com/_/TranslateWebserverUi/data/batchexecute?rpcids=' + rpc;
const bingPage = 'https://www.bing.com/translator';
const bingUrl = 'https://www.bing.com/ttranslatev3';
// The Bing form is larger than a translation. No cookie store or redirects.
const replies = new NetworkBroker(
  {domains:['translate.google.com','www.bing.com']} as PluginManifest,
  fetch, undefined, undefined, undefined, 512000,
);
const forms = new NetworkBroker(
  {domains:['www.bing.com']} as PluginManifest,
  fetch, undefined, undefined, undefined, 1024*1024,
);

type BingForm = {ig:string; iid:string; key:string; token:string; expires:number; sequence:number};

function parseBingForm(html:string):BingForm {
  const ig = html.match(/\bIG\s*:\s*"([A-Fa-f0-9]{1,128})"/)?.[1];
  const iid = html.match(/data-iid="(translator[\w.-]{1,100})"/)?.[1];
  const fields = html.match(/params_AbusePreventionHelper\s*=\s*(\[[^\]]+\])/);
  if (!ig || !iid || !fields) throw fail('PARSE',502);
  try {
    const [key,token,ttl] = JSON.parse(fields[1]);
    if (!Number.isSafeInteger(key) || typeof token!=='string' || !token || token.length>4096) throw fail('PARSE',502);
    const expires = Date.now() + (Number.isSafeInteger(ttl) ? Math.min(ttl,600000) : 300000);
    return {ig,iid,key:String(key),token,expires,sequence:0};
  } catch { throw fail('PARSE',502); }
}

function restoreLines(source:string, translated:string) {
  if (!source.includes('\n')) return translated;
  const parts = source.split(/(\r?\n)/);
  const lines = translated.split(/\r?\n/).filter(line=>line.trim());
  if (lines.length !== parts.filter(line=>line.trim()).length) return translated;
  let next = 0;
  return parts.map(part=>part.trim() ? lines[next++].trimEnd() : part).join('');
}

function parseGoogle(body:string):string {
  const raw = body.replace(/^\uFEFF?\)\]\}'/, '').trim();
  try {
    // Each batchexecute frame can have a byte count on its own line.
    for (const line of raw.split(/\r?\n/)) {
      if (/^\s*\d*\s*$/.test(line)) continue;
      const rows = JSON.parse(line);
      if (!Array.isArray(rows)) throw fail('PARSE', 502);
      const row = rows.find(item => item?.[0] === 'wrb.fr' && item[1] === rpc);
      if (!row) continue;
      const parts = JSON.parse(row[2])?.[1]?.[0]?.[0]?.[5];
      if (!Array.isArray(parts)) throw fail('PARSE', 502);
      return parts.map(part => {
        if (!Array.isArray(part) || typeof part[0] !== 'string') throw fail('PARSE', 502);
        return (part[2] === true ? ' ' : '') + part[0];
      }).join('').trim();
    }
  } catch { throw fail('PARSE', 502); }
  throw fail('PARSE', 502);
}

type TranslationWaiter={resolve:(text:string)=>void;reject:(error:unknown)=>void;cleanup:()=>void};
type TranslationJob={id:string;persist:boolean;key:string;text:string;locale:string;controller:AbortController;waiters:Set<TranslationWaiter>};
export class ContentTranslator {
  private active=0;private jobs:TranslationJob[]=[];private pending=new Map<string,TranslationJob>();
  private googleUntil=0;
  private microsoftUntil=0;
  private form?:BingForm;
  private opening?:Promise<BingForm>;
  constructor(private readonly transfer:(request:NetworkRequest)=>Promise<NetworkResponse> = request => (request.url===bingPage ? forms : replies).request(request),private readonly db?:DatabaseSync){}
  private canSave(){
    return !!this.db && this.db.prepare("SELECT value_json FROM app_settings WHERE key='incognito'").get()?.value_json!=='true';
  }
  async translate(text:string,locale:string,signal?:AbortSignal):Promise<string>{
    if(!text||text.length>1000||!locales.includes(locale)||/[\u0000-\u0008\u000b\u000c\u000e-\u001f]/.test(text))throw fail('BAD_REQUEST');signal?.throwIfAborted();
    const id=createHash('sha256').update(JSON.stringify(['google-bing',targetCode(locale),text])).digest('hex');
    const saved=this.db?.prepare('SELECT translation FROM content_translations WHERE id=?').get(id)?.translation;
    if(typeof saved==='string')return saved;
    const persist=this.canSave();
    const key=(persist?'save:':'temporary:')+id;
    if(Date.now()<Math.min(this.googleUntil,this.microsoftUntil))throw this.cooldownError();
    let job=this.pending.get(key);
    if(!job){if(this.jobs.length>=32)throw fail('RATE_LIMITED',429);job={id,persist,key,text,locale,controller:new AbortController(),waiters:new Set()};this.pending.set(key,job);this.jobs.push(job);}
    const shared=job;
    return new Promise((resolve,reject)=>{const waiter:TranslationWaiter={resolve,reject,cleanup:()=>signal?.removeEventListener('abort',abort)};
      const abort=()=>{if(!shared.waiters.delete(waiter))return;waiter.cleanup();reject(fail('CANCELLED',499));if(!shared.waiters.size){shared.controller.abort();if(this.pending.get(key)===shared)this.pending.delete(key);const at=this.jobs.indexOf(shared);if(at>=0)this.jobs.splice(at,1);}};
      shared.waiters.add(waiter);signal?.addEventListener('abort',abort,{once:true});if(signal?.aborted)abort();this.pump();});
  }
  private cooldownError(){return Object.assign(fail('RATE_LIMITED',429),{details:{reason:'TRANSLATION_COOLDOWN',retryAfterSeconds:Math.max(1,Math.ceil((Math.min(this.googleUntil,this.microsoftUntil)-Date.now())/1000))}});}
  private finish(job:TranslationJob,text?:string,error?:unknown){if(this.pending.get(job.key)===job)this.pending.delete(job.key);for(const waiter of job.waiters){waiter.cleanup();error===undefined?waiter.resolve(text!):waiter.reject(error);}job.waiters.clear();}
  private pump(){while(this.active<2&&this.jobs.length){const job=this.jobs.shift()!;if(!job.waiters.size)continue;this.active++;
    void this.load(job.text,job.locale,job.controller.signal).then(text=>{
      job.controller.signal.throwIfAborted();
      if (!text.trim()) throw fail('PARSE',502);
      if (job.persist && this.canSave()) {
        this.db!.prepare('INSERT OR REPLACE INTO content_translations(id,translation) VALUES(?,?)').run(job.id,text);
      }
      this.finish(job,text);
    }).catch(error=>{
      this.finish(job,undefined,error);
    }).finally(()=>{this.active--;this.pump();});}}
  private limit(provider:'googleUntil'|'microsoftUntil', response:NetworkResponse) {
    const header=response.headers?.['retry-after']?.trim();
    const wait=header && /^\d+$/.test(header) ? Math.min(86400,Math.max(30,Number(header))) : 30;
    this[provider]=Math.max(this[provider],Date.now()+wait*1000);
  }

  private checkMicrosoft(response:NetworkResponse) {
    if(response.status===429) {
      this.limit('microsoftUntil',response);
      throw fail('RATE_LIMITED',429);
    }
    if(response.status<200 || response.status>=300) throw fail('NETWORK',502);
  }

  private async bingForm() {
    if(this.form && this.form.expires>Date.now()) return this.form;
    // A shared GET carries no source text. Each caller checks cancellation
    // independently before sending its own translation.
    this.opening ??= this.transfer({
      url:bingPage, method:'GET', followRedirects:false, signal:AbortSignal.timeout(6000),
    }).then(response=>{
      this.checkMicrosoft(response);
      this.form=parseBingForm(response.body);
      return this.form;
    }).finally(()=>{this.opening=undefined;});
    return this.opening;
  }

  private async microsoft(text:string,locale:string,signal:AbortSignal) {
    signal.throwIfAborted();
    if(Date.now()<this.microsoftUntil) throw fail('RATE_LIMITED',429);
    const deadline=AbortSignal.any([signal,AbortSignal.timeout(12000)]);
    const form=await this.bingForm();
    deadline.throwIfAborted();
    if(Date.now()<this.microsoftUntil) throw fail('RATE_LIMITED',429);
    const query=new URLSearchParams({isVertical:'1',IG:form.ig,IID:form.iid+'.'+(++form.sequence)});
    const body=new URLSearchParams({fromLang:'auto-detect',to:locale,text,key:form.key,token:form.token});
    const response=await this.transfer({
      url:bingUrl+'?'+query,method:'POST',followRedirects:false,signal:deadline,
      headers:{'Content-Type':'application/x-www-form-urlencoded',Origin:'https://www.bing.com',Referer:bingPage},
      body:body.toString(),
    });
    if([400,401,403].includes(response.status) && this.form===form) this.form=undefined;
    this.checkMicrosoft(response);
    let data;
    try {data=JSON.parse(response.body);} catch {throw fail('PARSE',502);}
    if(data?.statusCode===429) {
      this.limit('microsoftUntil',response);
      throw fail('RATE_LIMITED',429);
    }
    const translation=data?.[0]?.translations?.[0];
    if(translation?.to!==locale || typeof translation.text!=='string' || !translation.text.trim()) {
      if(this.form===form) this.form=undefined;
      throw fail('PARSE',502);
    }
    return restoreLines(text,translation.text.trim());
  }

  private async load(text:string, locale:string, signal:AbortSignal) {
    if(Date.now()<Math.min(this.googleUntil,this.microsoftUntil)) throw this.cooldownError();
    const tl=targetCode(locale);
    let translated:string|undefined;
    if(Date.now()>=this.googleUntil) {
      const primary=AbortSignal.any([signal,AbortSignal.timeout(8000)]);
      const args=JSON.stringify([[text,'auto',tl,true],[null]]);
      const batch=JSON.stringify([[[rpc,args,null,'generic']]]);
      let response:NetworkResponse|undefined;
      try {
        response=await this.transfer({
          url:webUrl,method:'POST',followRedirects:false,signal:primary,
          headers:{'Content-Type':'application/x-www-form-urlencoded'},
          body:new URLSearchParams({'f.req':batch}).toString(),
        });
      } catch(error) {
        signal.throwIfAborted();
        const err=error as {code?:string;details?:{reason?:string}};
        if(!primary.aborted && err?.details?.reason!=='DNS' &&
          !['ECONNRESET','ECONNREFUSED','ETIMEDOUT','ENETUNREACH','EHOSTUNREACH','TIMEOUT'].includes(err?.code??'')) throw error;
      }
      if(response) {
        if(response.status===429) this.limit('googleUntil',response);
        else if(response.status>=200 && response.status<300) translated=parseGoogle(response.body);
        else if(![404,405,408,410,500,502,503,504].includes(response.status)) {
          throw Object.assign(fail('NETWORK',502),{details:{upstreamStatus:response.status,reason:'UPSTREAM_HTTP'}});
        }
      }
    }
    translated ??= await this.microsoft(text,locale,signal);
    if(!translated) throw fail('PARSE',502);
    return tl==='zh-CN' ? traditionalToSimplified(translated) : translated;
  }
}
export function registerTranslationRoutes(router:FastifyInstance,db:DatabaseSync,signal:(request:FastifyRequest)=>AbortSignal|undefined){
  const repository=new TagPackRepository(db);router.get('/tag-packs/available',async request=>({...await repository.available(signal(request)),requestId:request.id}));router.post('/tag-packs/download',async request=>({...await repository.install(request.body,signal(request)),requestId:request.id}));
  const translator=new ContentTranslator(undefined,db);const enabled=()=>{const row=db.prepare("SELECT value_json FROM app_settings WHERE key='contentTranslationEnabled'").get();return row&&JSON.parse(String(row.value_json))===true;};
  router.post('/translate',async request=>{const body=request.body as Row;if(!enabled()||body?.confirmed!==true)throw fail('CONFIRM_REQUIRED',409);if(typeof body.text!=='string'||typeof body.locale!=='string')throw fail('BAD_REQUEST');return {text:await translator.translate(body.text,body.locale,signal(request)),locale:body.locale,requestId:request.id};});
  router.post('/search/translate',async request=>{
    const body=request.body as Row;
    if (body?.automatic === true) {
      const setting = (key:string) => db.prepare("SELECT value_json FROM app_settings WHERE key=?").get(key)?.value_json;
      if (setting('incognito') === 'true' || setting('autoTranslateSearch') !== 'true') throw fail('CONFIRM_REQUIRED',409);
    }
    if(!enabled()||body?.confirmed!==true)throw fail('CONFIRM_REQUIRED',409);if(typeof body.text!=='string'||!Array.isArray(body.locales)||!body.locales.length||body.locales.length>8||body.locales.some(value=>typeof value!=='string'||!locales.includes(value)))throw fail('BAD_REQUEST');const text=body.text;const results=await Promise.allSettled((body.locales as string[]).map(locale=>translator.translate(text,locale,signal(request))));return {translations:Object.fromEntries(results.flatMap((result,index)=>result.status==='fulfilled'?[[String((body.locales as string[])[index]),result.value]]:[])),failed:results.filter(result=>result.status==='rejected').length,requestId:request.id};});
  router.get('/tag-packs',async request=>({items:db.prepare('SELECT source,locale,version,updated_at FROM tag_translation_packs ORDER BY source,locale').all(),requestId:request.id}));
  router.get('/tag-packs/:source/:locale',async request=>{const p=request.params as Row;const row=db.prepare('SELECT payload_json FROM tag_translation_packs WHERE source=? AND locale=?').get(String(p.source),String(p.locale));if(!row)throw fail('NOT_FOUND',404);return {...JSON.parse(String(row.payload_json)),requestId:request.id};});
  router.post('/tag-packs',async request=>({...storeTagPack(db,request.body),requestId:request.id}));
  router.delete('/tag-packs/:source/:locale',async request=>{const p=request.params as Row;db.prepare('DELETE FROM tag_translation_packs WHERE source=? AND locale=?').run(String(p.source),String(p.locale));return {deleted:true,requestId:request.id};});
}
