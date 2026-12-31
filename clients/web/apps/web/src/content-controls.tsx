import { DiscoveryTitle } from './discovery-translation.js';
import {PageLoading, RecoveryPage} from './page-ui.js';
import {restoreAlbum} from './voice-timeline.js';
import {PreviewGrid,ThumbnailPanel} from './thumbnail-panel.js';
import {MediaLightboxModal} from './shared/media-lightbox.js';
import {
  // 关联分组使用插件词典，保留未翻译的原站分组名。
  pluginText,
  // 读取通用界面文案和作品属性标签。
  t,
} from './i18n.js';
import {useCallback,useContext,useEffect,useRef,useState,useId,type ReactNode} from 'react';
import {api,request,type MediaTokenRequest} from './api.js';
import {useSiteAccount} from './shared/source-account-sheet.js';
import {SourceCatalog} from './app/app-context.js';
import {RelatedShelf, RelatedPanel} from './related-works.js';
import {CoverImage} from './cover-image.js';
export {MediaChoices} from './media-choices.js';
type Row=Record<string,unknown>;
export { InteractionPanel };
interface Page {items:Row[];hasNext?:boolean;cursor?:string;page?:number;reset?:boolean;sorts?:Array<{value:string;label:string}>;}
const enc=encodeURIComponent;
// Source duration is display text, not the seconds-valued common-filter field.
// Convert only ISO durations whose units are explicit; retain all source text otherwise.
function durationText(value:unknown){const text=String(value),match=/^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?$/i.exec(text.trim());if(!match||!match.slice(1).some(Boolean))return text;const seconds=Math.floor(Number(match[1]??0)*3600+Number(match[2]??0)*60+Number(match[3]??0));if(!Number.isSafeInteger(seconds))return text;const hours=Math.floor(seconds/3600),minutes=Math.floor(seconds%3600/60),rest=String(seconds%60).padStart(2,'0');return hours?`${hours}:${String(minutes).padStart(2,'0')}:${rest}`:`${minutes}:${rest}`;}
const errorText=(error:unknown)=>error instanceof Error?error.message:t("请求未能完成。");
function useContent<T>(path:string|undefined){const [data,setData]=useState<T>(),[error,setError]=useState(''),[loading,setLoading]=useState(false),[attempt,setAttempt]=useState(0),lastPath=useRef(path);useEffect(()=>{const pathChanged=lastPath.current!==path;lastPath.current=path;if(pathChanged)setData(undefined);setError('');if(!path){setLoading(false);return;}const abort=new AbortController();setLoading(true);void request<T>(path,{signal:abort.signal}).then(setData).catch(error=>{if(!abort.signal.aborted)setError(errorText(error));}).finally(()=>{if(!abort.signal.aborted)setLoading(false);});return()=>abort.abort();},[path,attempt]);return {data:lastPath.current===path?data:undefined,error,loading,retry:()=>setAttempt(n=>n+1)};}
export function ContentImage({authorization,alt,openOnError=false}:{authorization:MediaTokenRequest;alt:string;openOnError?:boolean}){return <div className="content-image"><CoverImage authorization={authorization} alt={alt} scope="cards" openOnError={openOnError}/></div>;}
interface WorkDetailsProps {work:Row;source:string;workId:string;readHref?:string;navigate?:(href:string)=>void;}
function dateText(value:unknown){const text=String(value);if(!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/.test(text))return text;const date=new Date(text);return Number.isFinite(date.getTime())?date.toLocaleString():text;}
export function WorkSummary({work}:{work:Row}) {
 const voice:Record<string,string>={audioOnly:t('纯音频'),videoOnly:t('带视频'),mixed:t('音画混合'),chineseSpoken:t('中文配音'),chineseSubtitled:t('中文字幕'),foreignOriginal:t('外语原版')};
 const parts = [work.subtitle&&work.subtitle!==work.title&&work.subtitle!==work.summary&&work.category!=='doujin'?work.subtitle:undefined,voice[String(work.voiceMediaForm)],voice[String(work.voiceLanguageStatus)],Array.isArray(work.authors)?work.authors.map(author=>typeof author==='string'?author:String((author as Row).name??(author as Row).label??'')).filter(Boolean).join(' · '):'',work.workCode,work.language,Array.isArray(work.editions)?work.editions.join(' · '):'',work.badge,work.duration!==undefined?durationText(work.duration):'',typeof work.pages==='number'&&work.pages>0?work.pages+' '+t('页'):'',work.rating!==undefined?t('评分')+' '+work.rating:'',work.likes!==undefined?t('点赞数')+' '+work.likes:'',work.views!==undefined?t('观看次数')+' '+work.views:'',work.uploaded?dateText(work.uploaded):''].filter(value=>value!==undefined&&value!==null&&String(value).trim()!=='');
 return parts.length?<p className="work-summary">{[...new Set(parts.map(String))].join(' · ')}</p>:null;
}
export function WorkFacts({work, expanded = false}: {work: Row; expanded?: boolean}) {
  const fields: [string, string][] = [
    ['releaseDate',t("发行日期")],
    ['duration',t("时长")],
    ['director',t("导演")],
    ['studio',t("制作商")],
    ['publisher',t("发行商")],
    ['rating',t("评分")],
    ['language',t("语言")],
    ['pages',t('页数')],
    ['characterCount',t('字数')],
    ['likes',t('点赞数')],
    ['views',t('观看次数')],
    ['uploaded',t('上传时间')],
    ['uploader',t('上传者')],
    ['size',t('大小')],
    ['comments',t('评论数')],
  ];
  const rows = fields.filter(([key]) => work[key] !== undefined && work[key] !== null && work[key] !== '');
  // A short byline belongs with the title. Larger sets need the full width of the details section.
  if (!rows.length || expanded !== (rows.length > 3)) return null;
  return (
    <dl className="work-facts">
      {rows.map(([key, label]) => (
        <div key={key}>
          <dt>{label}</dt>
          <dd>{key === 'duration' ? durationText(work[key])
            : ['releaseDate', 'uploaded'].includes(key) ? dateText(work[key]) : String(work[key])}</dd>
        </div>
      ))}
    </dl>
  );
}
async function resolveContentAddress(source:string,address:string,signal:AbortSignal) {
  const {items}=await api.resolveSearch(address,source,signal);
  const target=items[0];
  if(target?.href && /^\/(work|source)\//.test(target.href))return target.href;
  const external=new URL(target?.type==='external' && target.url?target.url:address);
  if(!['https:','http:'].includes(external.protocol)||external.username||external.password)throw Error(t('无法打开原站'));
  return external.href;
}

export function WorkAuthors({work,source,navigate}:{work:Row;source:string;navigate?:(href:string)=>void}){
 const spec=work.authorSearch as Row|undefined;
 const authors=Array.isArray(work.authors)?work.authors.flatMap(a=>typeof a==='string'?[a]:a&&typeof a==='object'?[String(a.name??a.label??'')]:[]).filter(Boolean):[];
 const tags=Array.isArray(work.tags)?work.tags:[];
 const [busy,setBusy]=useState(false),[error,setError]=useState('');
 const current=useRef<AbortController|undefined>(undefined);
 useEffect(()=>{setBusy(false);setError('');return()=>current.current?.abort();},[source,work.workId]);
 if(!authors.length && !spec)return null;
 const link=typeof spec?.url==='string'?spec.url:undefined;
 // 同名标签不指向作者主页，保留精确的作者入口。
 const hasProfile=link && (work.capabilities as Row|undefined)?.searchAuthors===true;
 if(!hasProfile && authors.some(name=>tags.some(tag=>tag.label===name)))return null;
 const names=authors.length?authors:[t(link?'浏览作者主页':'浏览作者作品')];
 async function follow(address:string,author:string){
   current.current?.abort();const controller=new AbortController();current.current=controller;
   setBusy(true);setError('');
   try{
     let href=await resolveContentAddress(source,address,controller.signal);if(href.startsWith('/source/') && new URL(href,location.origin).searchParams.get('authorQueue')==='1')href+='&author='+encodeURIComponent(author);
     if(controller.signal.aborted)return;
     if(href.startsWith('/')&&navigate)navigate(href);else window.location.assign(href);
   }catch(reason){if(!controller.signal.aborted)setError(errorText(reason));}
   finally{if(current.current===controller&&!controller.signal.aborted)setBusy(false);}
 }
 return <div className="tag-group">
   <div className="tag-heading"><small className="tag-group-title">{t("作者")}</small></div>
   <div className="tag-values">{names.map(name=>{
   if(link)return <button type="button" key={name} className="tag-choice" disabled={busy} onClick={()=>void follow(link,name)}>{name}</button>;
   const params=new URLSearchParams({source,q:String(spec?.keyword??name),scope:'all'});
   if(spec?.filters)params.set('filters',JSON.stringify(spec.filters));
   const href='/search?'+params;
   return <a className="tag-choice navigation-link" key={name} href={href} onClick={e=>{if(navigate&&e.button===0&&!e.metaKey&&!e.ctrlKey&&!e.altKey&&!e.shiftKey){e.preventDefault();navigate(href);}}}>{name}</a>;
 })}{error?<p role="alert">{error}</p>:null}</div></div>;
}
export function WorkEditions({work,source,navigate}: WorkDetailsProps) {
 const caps = (work.capabilities ?? {}) as Record<string,boolean>;
 const open=(href:string,event:React.MouseEvent<HTMLAnchorElement>)=>{if(navigate&&!event.ctrlKey&&!event.metaKey&&!event.shiftKey&&!event.altKey&&event.button===0){event.preventDefault();navigate(href);}};
 const code=typeof work.workCode==='string'?work.workCode.trim():'';
 const domain=useContext(SourceCatalog).data?.find(record=>record.source===source)?.manifest?.category;
 const searchEdition=(key:'source'|'category',scope:string)=>'/search?'+new URLSearchParams({q:code,scope:'all',[key]:scope});
 return <>{Array.isArray(work.editions)&&work.editions.length?<p>{t("版本：")}{work.editions.map(String).join(' · ')}</p>:null}
 {work.variants!==undefined?<details><summary>{t("其他版本")}</summary><VariantEntries source={source} value={work.variants} navigate={navigate}/></details>:null}
 {code?<div className="action-row">
   {caps.search?<a className="chip navigation-link" href={searchEdition('source',source)} onClick={e=>open(e.currentTarget.getAttribute('href')!,e)}>{t("站内查找版本")}</a>:null}
   {typeof domain==='string'&&domain?<a className="chip navigation-link" href={searchEdition('category',domain)} onClick={e=>open(e.currentTarget.getAttribute('href')!,e)}>{t("跨站查找版本")}</a>:null}
 </div>:null}
 </>;
}
export function WorkDetails({work,source,workId,navigate,readHref}:WorkDetailsProps){const caps=(work.capabilities??{}) as Record<string,boolean>,base='/api/v1/works/'+[source,workId].map(enc).join('/'),images=useContent<{images:Array<{mediaAuthorization:MediaTokenRequest;thumbnailAuthorization:MediaTokenRequest}>;thumbnails?:import("./thumbnail-panel.js").Thumbnail[]}>(base+'/content');const [image,setImage]=useState<number>();useEffect(()=>{setImage(undefined);},[base]);const magnets=useContent<Page>(caps.metadataMagnets?base+'/magnets':undefined);
 const manifest=useContext(SourceCatalog).data?.find(record=>record.source===source)?.manifest;
 const remoteRelated=!!caps.related && work.relatedAvailable!==false;
 const commentContext=typeof work.sourceUrl==='string' && /^https?:\/\//.test(work.sourceUrl) ? {url:work.sourceUrl} : {};
 return <section className="section-block" aria-label={t("完整作品资料")}>
 {images.data?<ThumbnailPanel initialItems={images.data.thumbnails??[]} readHref={readHref} navigate={navigate} source={source} workId={workId} available={caps.thumbnails===true} total={typeof work.thumbnailsTotal==='number'?work.thumbnailsTotal:undefined}/>:null}
 {images.loading&&caps.thumbnails?<section className="work-thumbnail-section work-thumbnail-loading" aria-busy="true"><PreviewGrid loading title={t("页面预览")} className="work-thumbnail-grid">{Array.from({length:6},(_,index)=><div className="work-thumbnail-link work-preview-skeleton" key={index} aria-hidden="true"/>)}</PreviewGrid></section>:null}
 {images.loading?<section className="work-preview-section work-preview-loading" aria-busy="true"><PreviewGrid loading title={t("预览图")} className="work-preview-grid">{Array.from({length:6},(_,index)=><div className="work-preview-button work-preview-skeleton" key={index} aria-hidden="true"/>)}</PreviewGrid><p role="status">{t("正在读取预览图")}</p></section>:images.error?<p role="status">{images.error}<button className="chip" onClick={images.retry}>{t("重试预览图")}</button></p>:images.data?.images.length?<section className="work-preview-section"><PreviewGrid title={t("预览图")} className="work-preview-grid">{images.data.images.map((entry,index)=><figure key={index} className="preview-target"><ContentImage authorization={entry.thumbnailAuthorization} alt=""/><button type="button" className="work-preview-button" aria-label={t("查看第")+(index+1)+t("张大图")} aria-haspopup="dialog" onClick={()=>setImage(index)}/></figure>)}</PreviewGrid><MediaLightboxModal open={image!==undefined} title={String(work.title??t("预览图"))} items={images.data.images.map((entry,idx)=>({id:String(idx),type:'image' as const,authorization:entry.mediaAuthorization}))} index={image??0} onIndexChange={setImage} onClose={()=>setImage(undefined)}/></section>:null}
 {caps.metadataMagnets?<section><h2>{t("磁链")}</h2>{magnets.loading?<p role="status">{t("正在读取磁链")}</p>:magnets.error?<p role="status">{magnets.error}<button className="chip" onClick={magnets.retry}>{t("重试磁链")}</button></p>:magnets.data?.items.length?<ul>{magnets.data.items.map((item,index)=><li key={index}><a href={String(item.url)} rel="noreferrer">{String(item.name||t("磁链 ")+(index+1))}</a>{item.size?' · '+String(item.size):''} <button className="chip" disabled={!navigator.clipboard} onClick={()=>void navigator.clipboard.writeText(String(item.url)).catch(()=>undefined)}>{t("复制磁链")}</button></li>)}</ul>:<p>{t("暂无磁链。")}</p>}</section>:null}
 {caps.comments&&work.commentsAvailable!==false?<CommentsPanel key={base} source={source} workId={workId} context={commentContext}/>:null}
 {typeof work.series === 'string' && work.series.trim()
   ? <details><summary>{t("系列")}</summary><PublicFacts value={work.series}/></details>
   : <RelatedShelf key={base+'/series'} title={t("系列")} source={source} items={work.series} navigate={navigate}/>}
 {Array.isArray(work.relatedSections) && work.relatedSections.map((section,index) =>
   <RelatedShelf key={base+"/section/"+index} title={typeof section?.title === "string" && section.title.trim() ? pluginText(manifest ?? {}, section.title) : t("相关作品")} source={source} items={section?.items} navigate={navigate}/>)}
 <RelatedPanel key={base+"/related/"+remoteRelated} source={source} workId={workId} initial={work.related} remote={remoteRelated} navigate={navigate}/>
 </section>;
}
function PublicFacts({value}:{value:unknown}):ReactNode {if(value===null||value===undefined)return null;if(typeof value==='string')return /^https:\/\//.test(value)?<a href={value} target="_blank" rel="noreferrer">{value}</a>:<span>{value}</span>;if(typeof value!=='object')return <span>{String(value)}</span>;if(Array.isArray(value))return <ul>{value.map((v,i)=><li key={i}><PublicFacts value={v}/></li>)}</ul>;return <dl>{Object.entries(value).map(([key,v])=><div key={key}><dt>{key}</dt><dd><PublicFacts value={v}/></dd></div>)}</dl>;}
function VariantEntries({value,source,navigate}:{value:unknown;source:string;navigate?:(href:string)=>void}):ReactNode {
 if(Array.isArray(value))return <ul>{value.map((entry,index)=><li key={index}><VariantEntries value={entry} source={source} navigate={navigate}/></li>)}</ul>;
 if(value && typeof value==='object'){
   const row=value as Row;
   if(Array.isArray(row.items))return <section><h3>{String(row.title??t("相关作品"))}</h3><VariantEntries value={row.items} source={source} navigate={navigate}/></section>;
   const id=row.workId??row.id;
   if(typeof id==='string'){
     const href='/work/'+[typeof row.source==='string'?row.source:source,id].map(enc).join('/');
     const editions=Array.isArray(row.editions)?row.editions.filter((label):label is string=>typeof label==='string'&&Boolean(label.trim())):[];
     return <a href={href} onClick={event=>{if(navigate&&!event.ctrlKey&&!event.metaKey&&!event.shiftKey&&!event.altKey&&event.button===0){event.preventDefault();navigate(href);}}}>{editions.length?editions.map(label=>t(label)).join(' · '):typeof row.title === 'string' ? <DiscoveryTitle text={row.title} /> : id}</a>;
   }
 }
 return <PublicFacts value={value}/>;
}
const commentTargetKey = 'park.comment-link-target';

export function CommentLinkDestination() {
  const [error,setError]=useState('');
  const [attempt,setAttempt]=useState(0);
  const [retryable,setRetryable]=useState(false);
  useEffect(()=>{
    const controller=new AbortController();
    async function navigate(){
      try {
        setError('');
        const target=JSON.parse(sessionStorage.getItem(commentTargetKey) ?? 'null');
        if(typeof target?.source!=='string'||typeof target?.address!=='string')throw Error(t('无法打开原站'));
        setRetryable(true);
        const href=await resolveContentAddress(target.source,target.address,controller.signal);
        if(controller.signal.aborted)return;
        const policy=document.createElement('meta');
        policy.name='referrer';policy.content='no-referrer';document.head.append(policy);
        window.location.replace(href);
        sessionStorage.removeItem(commentTargetKey);
      } catch(reason) {
        if(!controller.signal.aborted)setError(errorText(reason));
      }
    }
    void navigate();
    return ()=>controller.abort();
  },[attempt]);
  if (error) return <RecoveryPage title={t('无法打开原站')}
    detail={error === t('无法打开原站') ? t('请检查链接，或返回发现继续浏览。') : error}>
    {retryable && <button className="primary-link" type="button" onClick={() => setAttempt(n => n + 1)}>{t('重试')}</button>}
    <a className={retryable ? 'chip' : 'primary-link'} href="/discover">{t('返回发现')}</a>
  </RecoveryPage>;
  return <PageLoading />;
}

function CommentLink({source,address,children}:{source:string;address:string;children:ReactNode}) {
  const [error,setError]=useState('');
  function open(event:React.MouseEvent<HTMLAnchorElement>) {
    if((event.button!==0 && event.button!==1) || event.altKey)return;
    event.preventDefault();
    const tab=window.open('about:blank','_blank');
    if(!tab){setError(t('无法打开原站'));return;}
    tab.opener=null;
    try {
      tab.sessionStorage.setItem(commentTargetKey,JSON.stringify({source,address}));
      tab.location.replace('/open-comment');
      setError('');
    } catch {
      tab.close();setError(t('无法打开原站'));
    }
  }
  return <><a href={address} target="_blank" rel="noreferrer" onClick={open} onAuxClick={open}>{children}</a>{error?<span role="alert">{error}</span>:null}</>;
}

function CommentBody({blocks,source}:{blocks:Row[];source:string}){return <>{blocks.map((block,index)=>block.type==='image'?<ContentImage key={index} openOnError authorization={block.mediaAuthorization as MediaTokenRequest} alt={t("评论图片")}/>:block.type==='link'?<CommentLink key={index} source={source} address={String(block.url)}>{String(block.text)}</CommentLink>:block.type==='quote'?<blockquote key={index}><DiscoveryTitle text={String(block.text ?? '')} /></blockquote>:<span key={index} style={{whiteSpace:'pre-wrap'}}><DiscoveryTitle text={String(block.text??'')} /></span>)}</>;}
function CommentText({blocks,source}:{blocks:Row[];source:string}) {
 const [expanded,setExpanded]=useState(false);
 let remaining=800;
 const preview:Row[]=[];
 for(const block of blocks){
   const text=String(block.text??'');
   if(remaining>0){
     let end=Math.min(text.length,remaining);
     if(end<text.length && end>0 && /[\uD800-\uDBFF]/.test(text[end-1]!))end--;
     preview.push(end===text.length?block:{...block,text:text.slice(0,end)});
   }
   remaining-=text.length;
 }
 const long=remaining<0;
 return <><CommentBody source={source} blocks={long&&!expanded?preview:blocks}/>{long?<button type="button" className="chip" aria-expanded={expanded} onClick={()=>setExpanded(!expanded)}>{t(expanded?'收起':'展开全文')}</button>:null}</>;
}
export function CommentsPanel({source,workId,context={}}:{source:string;workId:string;context?:Row}){
 const [open,setOpen]=useState(false);
 const [started,setStarted]=useState(false);
 const bodyId=useId();
 const [sort,setSort]=useState('default'), [items,setItems]=useState<Row[]>([]);
 const [hasNext,setHasNext]=useState(false), [sorts,setSorts]=useState<Page['sorts']>([]);
 const [error,setError]=useState(''), [loading,setLoading]=useState(false);
 const control=useRef<AbortController|undefined>(undefined);
 const next=useRef<{page:number;cursor?:string}>({page:1});
 const received=useRef(new Map<unknown,Row>());
 const retryRefresh=useRef(false);
 const [revision,setRevision]=useState(0);
 const contextKey=JSON.stringify(context);
 const load=useCallback(async(refresh=false)=>{
   control.current?.abort();
   const abort=new AbortController();
   control.current=abort;
   setLoading(true);setError('');
   retryRefresh.current=refresh;
   const {page,cursor}=refresh?{page:1,cursor:undefined}:next.current;
   try{
     const params=new URLSearchParams({sort,page:String(page),context:contextKey});
     if(cursor!==undefined)params.set('cursor',cursor);
     const value=await request<Page>('/api/v1/works/'+[source,workId].map(enc).join('/')+'/comments?'+params,{signal:abort.signal});
     if(abort.signal.aborted)return;
     if(refresh||value.reset){received.current.clear();setRevision(n=>n+1);}
     const previous=received.current.size;
     for(const item of value.items)received.current.set(item.id,item);
     setItems([...received.current.values()]);
     setHasNext(value.hasNext===true && received.current.size>previous && (value.cursor==null || value.cursor!==cursor));
     next.current={page:(value.page??(value.reset?1:page))+1,cursor:value.cursor??undefined};
     if(value.sorts?.length)setSorts(value.sorts);
   }catch(error){if(!abort.signal.aborted)setError(errorText(error));}
   finally{if(!abort.signal.aborted)setLoading(false);}
 },[source,workId,sort,contextKey]);
 useEffect(()=>{
   if (!started) return;
   next.current={page:1};received.current.clear();setItems([]);setHasNext(false);setSorts([]);
   void load();return()=>control.current?.abort();
 },[load,started]);
 return <section className="detail-secondary" aria-label={t("作品评论")}>
   <div className="comment-tools">
     <button className="comment-toggle" type="button" aria-expanded={open} aria-controls={bodyId}
       onClick={()=>{setStarted(true);setOpen(value=>!value);}}>
       <span>{t("评论")}</span>
       {started && !loading && !error ? <span>{items.length}{hasNext ? '+' : ''}</span> : null}
       <span aria-hidden="true">{open ? '−' : '+'}</span>
     </button>
     {open && <button className="chip" disabled={loading} onClick={()=>void load(true)}>{t("刷新")}</button>}
   </div>
   <div id={bodyId} hidden={!open}>
   {sorts?.length?<label>{t("评论排序 ")}<select value={sort} onChange={e=>setSort(e.target.value)}>{sorts.map(s=><option key={s.value} value={s.value}>{s.label}</option>)}</select></label>:null}
   <ul className="comment-list">{items.map(item=><CommentItem key={revision+':'+String(item.id)} item={item} source={source} workId={workId} context={context}/>)}</ul>
   {loading?<p role="status">{t("正在读取评论")}</p>:null}
   {error?<p role="alert">{error}<button className="chip" onClick={()=>void load(retryRefresh.current)}>{t("重试评论")}</button></p>:!items.length&&!loading?<p>{t("暂无可读评论。")}</p>:null}
   {hasNext&&!error?<button className="chip" disabled={loading} onClick={()=>void load()}>{t("加载更多评论")}</button>:null}
   </div>
 </section>;
}
function CommentItem({item,source,workId,context}:{item:Row;source:string;workId:string;context:Row}){
 const initial=Array.isArray(item.replies)?item.replies as Row[]:[];
 const [replies,setReplies]=useState(initial),[hasNext,setHasNext]=useState(item.repliesAvailable===true);
 const [loaded,setLoaded]=useState(false),[error,setError]=useState(''),[loading,setLoading]=useState(false);
 const abort=useRef<AbortController|undefined>(undefined),next=useRef<{page:number;cursor?:string}>({page:1});
 const retryRefresh=useRef(false);
 useEffect(()=>()=>abort.current?.abort(),[]);
 const load=async(refresh=false)=>{
   if(abort.current||(!refresh&&!hasNext))return;
   const controller=new AbortController();
   abort.current=controller;setLoading(true);setError('');
   retryRefresh.current=refresh;
   const {page,cursor}=refresh?{page:1,cursor:undefined}:next.current;
   try{
     const query=new URLSearchParams({parentId:String(item.id),sort:'default',page:String(page),context:JSON.stringify(context)});
     if(cursor!==undefined)query.set('cursor',cursor);
     const value=await request<Page>('/api/v1/works/'+[source,workId].map(enc).join('/')+'/comments?'+query,{signal:controller.signal});
     if(controller.signal.aborted)return;
     const entries=new Map((refresh||value.reset?[]:replies).map(row=>[row.id,row]));
     const previous=entries.size;
     for(const row of value.items)entries.set(row.id,row);
     next.current={page:(value.page??(value.reset?1:page))+1,cursor:value.cursor??undefined};
     setReplies([...entries.values()]);setLoaded(true);
     setHasNext(value.hasNext===true&&(page===1||entries.size>previous)&&(value.cursor==null||value.cursor!==cursor));
   }catch(failure){if(!controller.signal.aborted)setError(errorText(failure));}
   finally{if(!controller.signal.aborted){abort.current=undefined;setLoading(false);}}
 };
 const author=(item.author??{}) as Row;
 return <li className="comment-entry">
   <p className="comment-byline"><strong>{String(author.name??'')}</strong>{item.date?<span>{String(item.date)}</span>:null}</p>
   {item.spoiler?<details><summary>{t("显示剧透内容")}</summary><CommentText source={source} blocks={item.body as Row[]}/></details>:<CommentText source={source} blocks={item.body as Row[]}/>}
   {item.repliesAvailable===true||replies.length>0?<details onToggle={event=>{
     if(event.currentTarget.open&&!loaded&&!error)void load();
   }}>
     <summary>{t("查看回复")}</summary>
     {item.repliesAvailable===true&&loaded?<button className="chip" disabled={loading} onClick={()=>void load(true)}>{t("刷新")}</button>:null}
     <ul>{replies.map(reply=><CommentItem key={String(reply.id)} item={reply} source={source} workId={workId} context={context}/>)}</ul>
     {loading?<p role="status">{t("正在读取回复")}</p>:null}
     {error?<p role="alert">{error} <button className="chip" onClick={()=>void load(retryRefresh.current)}>{t("重试")}</button></p>:null}
     {!error&&loaded&&hasNext?<button className="chip" disabled={loading} onClick={()=>void load()}>{t("加载更多")}</button>:null}
   </details>:null}
 </li>;
}

type InteractionProps = {source:string; workId:string; title:string};

function InteractionPanel({source,workId,title}:InteractionProps) {
  const manifest = useContext(SourceCatalog).data?.find(site => site.source === source)?.manifest;
  const account = useSiteAccount(source, Boolean(manifest?.account), 0);
  const path='/api/v1/works/'+[source,workId].map(enc).join('/')+'/interaction';
  const state=useContent<{result:unknown}>(path);
  const [error,setError]=useState(''),[busy,setBusy]=useState(false);
  const [pending,setPending]=useState<{type:string;value:unknown;label:string}|null>(null);
  const states=Array.isArray(state.data?.result)?state.data.result:[];
  const commit=async()=>{
    if(!pending||busy)return;
    setBusy(true);
    try{
      await request(path,{method:'POST',body:JSON.stringify({confirmed:true,request:{type:pending.type,value:pending.value}})});
      setPending(null);
      state.retry();
      setError('');
    }catch(error){setError(errorText(error));}
    finally{setBusy(false);}
  };
  const ask=(type:'favorite'|'like'|'rating',value:boolean|number)=>{
    const action = type === 'favorite' ? t(value ? '在原站收藏' : '取消原站收藏')
      : type === 'like' ? t(value ? '原站点赞' : '取消点赞') : t('原站评分') + ' · ' + String(value);
    const target = [String(manifest?.name ?? source), title, manifest?.account ? account.label : ''].filter(Boolean).join(' · ');
    setPending({type,value,label:[action, target, t('使用当前登录账号，保存到原站用于表达喜好')].filter(Boolean).join(' · ')});
  };
  return <section>
    <h2>{t('原站互动')}</h2>
    <p>{t('此操作提交到原站，与应用书架独立。')}</p>
    {state.loading?<p role="status">{t('正在读取原站状态')}</p>:state.error?<p role="status">{state.error}<button className="chip" onClick={state.retry}>{t('重试原站状态')}</button></p>:states.map((raw,index)=>{
      const item=raw as Row;
      if(item.value===true && item.canUnset===false && (item.type==='favorite'||item.type==='like'))return <span key={index}>{item.type==='favorite'?t('已收藏'):t('原站点赞')}</span>;
      return item.type==='favorite'?<button type="button" className="chip" key={index} disabled={busy||!!pending} onClick={()=>ask('favorite',!item.value)}>{item.value?t('取消原站收藏'):t('在原站收藏')}</button>
        :item.type==='like'?<button type="button" className="chip" key={index} disabled={busy||!!pending} onClick={()=>ask('like',!item.value)}>{item.value?t('取消点赞'):t('点赞')}</button>
        :item.type==='rating'?<label key={index}>{t('原站评分 ')}<select disabled={busy||!!pending} value={item.value===null?'':String(item.value??'')} onChange={e=>{if(e.target.value)ask('rating',Number(e.target.value));}}><option value="">{t('尚未评分')}</option>{[.5,1,1.5,2,2.5,3,3.5,4,4.5,5].map(n=><option key={n} value={n}>{n}</option>)}</select></label>
        :<PublicFacts key={index} value={item}/>;
    })}
    {pending?<div className="interaction-inline-confirm" role="alertdialog" aria-label={t('原站互动')}>
      <p>{pending.label}</p>
      <div className="action-row">
        <button type="button" className="secondary-link" disabled={busy} onClick={()=>void commit()}>{t('继续')}</button>
        <button type="button" className="chip" disabled={busy} onClick={()=>setPending(null)}>{t('取消')}</button>
      </div>
    </div>:null}
    {error?<p role="alert">{error}</p>:null}
  </section>;
}
export type ChapterLink = {chapterId:string;title:string;duration?:number|null;nodeType?:string|null;taskId?:string};
export type ChapterNavigation = {current?:ChapterLink;previous:ChapterLink|null;next:ChapterLink|null;items:ChapterLink[];page:{nextCursor:string|null}};
export const navigationPath = (source:string,workId:string,chapterId:string) =>
  '/api/v1/works/'+[source,workId].map(enc).join('/')+'/navigation/'+enc(chapterId);

export function ReaderNavigation({source,workId,chapterId,children,voice,video,onAdjacent,directoryOnly,footer,offline}:{
 offline?:ChapterNavigation;
 footer?:boolean;directoryOnly?:boolean;voice?:boolean;video?:boolean;onAdjacent?:(links:{previous?:string;next?:string})=>void;source:string;workId:string;chapterId:string;children?:ReactNode}){
 const directory=useRef<HTMLDialogElement>(null),directoryTrigger=useRef<HTMLButtonElement>(null),directoryTitle=useId();
 type Chapter=ChapterLink;
 type Navigation=ChapterNavigation;
 const base=navigationPath(source,workId,chapterId);
 const loaded=useContent<Navigation>(offline ? undefined : base);
 const chapters=offline ? {...loaded,data:offline} : loaded,[extra,setExtra]=useState<Chapter[]>([]),[cursor,setCursor]=useState<string|null>(),[busy,setBusy]=useState(false),[error,setError]=useState(''),active=useRef<AbortController|undefined>(undefined);
 useEffect(()=>{setExtra([]);setCursor(undefined);setError('');return()=>active.current?.abort();},[base]);
 useEffect(()=>{
   const nav = chapters.data;
   if (!voice || !nav) return;
   const queue = [...nav.items,...extra];
   const index = queue.findIndex(item => item.chapterId === chapterId);
   if (index < 0 && nav.current?.chapterId === chapterId) {
     // Stay contiguous on a deep link beyond the loaded directory page.
     queue.splice(0,queue.length,...(nav.previous ? [nav.previous] : []),nav.current);
   }
   if (nav.next && queue.at(-1)?.chapterId === chapterId) queue.push(nav.next);
   restoreAlbum(source,workId,chapterId,queue,!!offline);
 },[source,workId,chapterId,voice,chapters.data,extra]);
 const nextCursor=cursor===undefined?chapters.data?.page.nextCursor:cursor,more=async()=>{if(!nextCursor)return;const c=new AbortController();active.current?.abort();active.current=c;setBusy(true);try{const result=await request<Navigation>(base+(offline?'?offline=true&cursor=':'?cursor=')+enc(nextCursor),{signal:c.signal});if(!c.signal.aborted){setExtra(prior=>[...prior,...result.items]);setCursor(result.page.nextCursor);setError('');}}catch(error){if(!c.signal.aborted)setError(errorText(error));}finally{if(!c.signal.aborted)setBusy(false);}};
 const rows=[...(chapters.data?.items??[]),...extra];
 const href=(row:Chapter)=>offline
   ? row.taskId ? '/offline/'+enc(row.taskId) : undefined
   : (window.location.pathname.startsWith('/watch/')?'/watch/':'/read/')+[source,workId,row.chapterId].map(enc).join('/');
 const previous=chapters.data?.previous ? href(chapters.data.previous) : undefined;
 const next=chapters.data?.next ? href(chapters.data.next) : undefined;
 useEffect(()=>{ onAdjacent?.({previous,next}); },[base,previous,next,onAdjacent]);
 const directoryLabel=t(voice?'音声目录':video?'选集':'章节目录');
 const before=t(voice?'上一条':video?'上一集':'上一章');
 const after=t(voice?'下一条':video?'下一集':'下一章');
 const panel = <>
   <button ref={directoryTrigger} type="button" className={directoryOnly ? 'audio-directory' : 'chip'}
     onClick={()=>directory.current?.showModal()} aria-haspopup="dialog">
     {directoryOnly && <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" aria-hidden="true">
       <path d="M4 6h16M4 12h10M4 18h8" /><path fill="currentColor" stroke="none" d="M16 10.5v10l7-5z" />
     </svg>}
     {directoryLabel}
   </button>
   <dialog ref={directory} className="reader-directory-dialog" aria-labelledby={directoryTitle} onClose={()=>directoryTrigger.current?.focus()}>
     <header><h2 id={directoryTitle}>{directoryLabel}</h2><button className="chip" type="button" onClick={()=>directory.current?.close()}>{t("关闭")}</button></header>
     {chapters.error ? <p role="status">{chapters.error}<button className="chip" onClick={chapters.retry}>{t("重试目录")}</button></p>
       : <ol>{rows.map(c=><li key={c.chapterId}><a href={href(c)} aria-current={c.chapterId===chapterId?'page':undefined}>{c.title}</a></li>)}</ol>}
     {nextCursor && <button className="chip" disabled={busy} onClick={()=>void more()}>{t("继续读取目录")}</button>}
     {error && <p role="status">{error}</p>}
   </dialog>
 </>;
 if(directoryOnly) return panel;
 return <nav aria-label={voice||video?directoryLabel:footer?t("章末导航"):t("阅读目录与章节")} className="reader-controls" style={{color:'inherit'}}>
   {previous ? <a className="chip navigation-link" href={previous}>{before}</a> : <button className="chip" disabled>{before}</button>}
   {panel}
   {next ? <a className="chip navigation-link" href={next}>{after}</a> : <button className="chip" disabled>{after}</button>}
   {children}
 </nav>;
}
