// Run after pnpm build. Uses an isolated temporary database and a single loopback Chromium.
import assert from 'node:assert/strict';
import {gunzipSync} from 'node:zlib';
import {migrateLibraryRows} from '../apps/api/dist/library-migration.js';
import {encodeParkbak, exportBackup, importBackup, normalizeIncomingBackup, previewBackupImport} from '../apps/api/dist/backup.js';
import {VolumeKey} from '../apps/api/dist/data-key.js';
import {randomBytes,randomUUID} from 'node:crypto';
import {createRequire} from 'node:module';
import {mkdtemp, readFile, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {AppDatabase} from '../apps/api/dist/database.js';
import {SourceCatalog} from '../apps/api/dist/catalog.js';
import {buildApp} from '../apps/api/dist/index.js';
import {validateManifest} from '../packages/source-contract/dist/index.js';

function checkLibraryMerge() {
  const fixture=new AppDatabase(':memory:');
  const sql=fixture.db;
  try {
    // Mirror the additional columns installed by park-daemon on a file database.
    sql.exec('ALTER TABLE chapters ADD COLUMN page_count INTEGER; ALTER TABLE chapters ADD COLUMN page_updated_ms INTEGER; ALTER TABLE chapters ADD COLUMN position_updated_ms INTEGER;');
    const time=1700000000000;
    const sample=(source,title,values={})=>normalizeIncomingBackup({
      format:'parkbak',version:1,createdAt:time,library:{
        works:[{source,id:'book',item:{title:'Sample',mediaKind:'comic'},favorite:true}],
        chapters:[{source,workId:'book',chapterId:'a',title,read:false,lastPage:15,pageCount:90,
          progressUpdatedAt:time,position:0,duration:0,...values}],
      },
    },sql);
    const original=sample('demo','第1章 上');
    importBackup(sql,original);
    const query=sql.prepare("SELECT * FROM chapters WHERE source='demo'");
    assert.equal(query.get().page_count,90);
    assert.equal(query.get().position_updated_ms,null);
    const roundtrip=JSON.parse(gunzipSync(encodeParkbak(exportBackup(sql,['works','chapters']))));
    assert.equal(roundtrip.library.chapters[0].pageCount,90);
    assert.equal(roundtrip.library.chapters[0].positionUpdatedAt,null);
    sql.exec("UPDATE chapters SET title='New',version=8,page_progress=44,progress_updated_at='2025-01-01T00:00:00.000Z' WHERE source='demo'");
    const previous=query.get();
    assert.equal(previewBackupImport(sql,original).partitions.chapters.retained,1);
    assert.deepEqual(query.get(),previous);
    for(let i=0;i<2;i++)importBackup(sql,original);
    assert.deepEqual(query.get(),previous);
    const newer=sample('demo','Old',{progressUpdatedAt:1800000000000});
    for(let i=0;i<2;i++)importBackup(sql,newer);
    assert.equal(query.get().version,9);
    assert.equal(query.get().title,'New');
    sql.exec("UPDATE chapters SET title='第1章 上' WHERE source='demo'");
    importBackup(sql,sample('peer','第1章 下'));
    sql.exec("UPDATE chapters SET page_progress=NULL,read_state='unread',progress_updated_at=NULL WHERE source='peer'");
    const migrate=()=>migrateLibraryRows(fixture,{source:'demo',workId:'book'},{source:'peer',workId:'book'},
        {progress:true,categories:true,removeOld:true});
    assert.equal(migrate().removed,false);
    sql.prepare("UPDATE chapters SET title='第1章 上',node_metadata_json=? WHERE source='peer'")
      .run(JSON.stringify({absentFromDirectory:true}));
    const hidden=migrate();
    assert.equal(hidden.unmatched,1);
    assert.equal(hidden.removed,false);
    assert.equal(sql.prepare("SELECT page_progress FROM chapters WHERE source='peer'").get().page_progress,null);
    sql.exec("UPDATE chapters SET node_metadata_json='{}' WHERE source='peer'");
    assert.equal(migrate().removed,true);
    const unread=sample('zero','A',{lastPage:0,positionUpdatedAt:time}).chapters[0];
    assert.equal(unread.read_state,'unread');
    assert.equal(unread.video_position,null);
    const zero=sample('zero','A',{lastPage:0,readState:'reading'}).chapters[0];
    assert.equal(zero.page_progress,0);
    const novel=normalizeIncomingBackup({format:'parkbak',version:1,createdAt:time,library:{chapters:[
      {source:'novel',workId:'book',chapterId:'a',mediaKind:'novel',lastPage:2468,pageCount:5555,progressUpdatedAt:time},
    ]}},sql).chapters[0];
    assert.equal(novel.text_offset,2468);
    assert.equal(novel.page_progress,null);
    console.log('PASS backup replay, progress units, hidden chapters and migration');
  } finally {sql.close();}
}
checkLibraryMerge();

const root=fileURLToPath(new URL('../',import.meta.url)), dist=join(root,'apps/web/dist');
const {chromium}=createRequire(join(root,'apps/browser-worker/package.json'))('playwright');
const data=await mkdtemp(join(tmpdir(),'park-navigation-'));
const db=new AppDatabase(join(data,'fixture.sqlite')), token=randomUUID(), calls=[];
new VolumeKey(randomBytes(32)).bind(db.db);
const site='https://fixture.invalid/', url=id=>site+encodeURIComponent(id);
const manifest=(key,category,type,capabilities,extra={})=>({
  apiVersion:2,key,name:key,version:'0.0.1',minAppVersion:'0.16.1',category,type,
  homepage:site,domains:['fixture.invalid'],capabilities,...extra,
});
const ranked={rankings:[{key:'top',label:'Paper board',category:'doujin',metric:'Stars'}]};
const manifests=[
  manifest('paper_board','doujin','comic',{detail:true,chapter:true,rankings:true,search:true},ranked),
  manifest('paper_peer','doujin','comic',{detail:true,chapter:true,search:true}),
  manifest('blue_board','illustration','comic',{detail:true,chapter:true,rankings:true,search:true},{rankings:[{key:'top',label:'Blue board',category:'illustration',metric:'Stars'}]}),
  manifest('paper_meta','doujin','comic',{metadataSearch:true,metadataDetail:true},{metadataOnly:true}),
  manifest('voice_demo','asmr','voice',{detail:true,videos:true,voiceDirectory:true,voiceResource:true},
    {media:{mode:'native',origin:'https://fixture.invalid',domains:['fixture.invalid']}}),
  manifest('paper_novel','novel','novel',{detail:true,textChapter:true}),
];
for (const entry of manifests) validateManifest(entry);
const records=manifests.map(m=>({source:m.key,manifest:m,enabled:true,packagePath:'synthetic-'+m.key}));
const nodes={
  root:[['alpha','directory'],['beta','directory']], alpha:[['a','audio'],['b','audio'],['text','script'],['captions','subtitle']],
  beta:[['a2','audio'],['a3','video'],['nested','directory']],nested:[['deep','audio']],
};
const catalog=new SourceCatalog(db,{registry:{list:()=>records,get:k=>records.find(r=>r.source===k)},invoke:async(m,_path,verb,args)=>{
  calls.push([m.key,verb,args]);
  if(verb==='rankings')return args.queryOptions?[]:{items:[{kind:'work',id:'rank',title:'Paper result',keyword:'Paper & Maps',rank:1}],hasNext:false};
  if(verb==='search'||verb==='metadataSearch')return {items:[{id:'hit',title:'Paper result',url:url('hit'),mediaKind:m.type,category:m.category}],hasNext:false};
  if(verb==='metadataDetail')return {id:args.id,title:'Paper reference',code:'P-42',url:url(args.id)};
  if(verb==='detail')return {id:args.id,title:'Book '+args.id,url:url(args.id),mediaKind:m.type,category:m.category,...(m.type==='voice'
    ? {voiceRoot:{id:'root',name:'Root',type:'directory'}}:{chapters:[{id:'ch1',title:'First'},{id:'ch2',title:'Second'}]})};
  if(verb==='voiceDirectory')return {items:(nodes[args.directoryId]??[]).map(([id,type])=>({id,type,name:id})),hasNext:false};
  if(verb==='videos')return [{label:'Audio',url:url(args.chapterId)+'.wav',format:'wav'}];
  if(verb==='chapter')return {pages:[{url:url('page.png'),width:1,height:1}]};
  if(verb==='textChapter')return {paragraphs:['Paper paragraph']};
  throw Error('Unexpected synthetic operation '+verb);
}});
const now=new Date().toISOString();
for(const m of manifests)db.db.prepare('INSERT INTO source_registry(source,manifest_json,enabled,updated_at) VALUES(?,?,1,?)').run(m.key,JSON.stringify(m),now);
for(const [k,v] of Object.entries({ageConfirmed:true,onboardingCompleted:true,language:'zh-Hans',homeSourceOrder:['paper_peer','paper_board']}))
  db.db.prepare('INSERT OR REPLACE INTO app_settings(key,value_json,updated_at) VALUES(?,?,?)').run(k,JSON.stringify(v),now);
const app=buildApp(db,undefined,{sessionMode:'server',authToken:token,dataDirectory:data,downloadDir:join(data,'downloads'),catalog});
app.get('/*',async(req,rep)=>{
  const name=decodeURIComponent(new URL(req.url,'http://localhost').pathname);
  if(name.startsWith('/api/')||name.includes('..'))return rep.code(404).send();
  const part=name.startsWith('/assets/')?name.slice(1):'index.html';
  try{return rep.type(part.endsWith('.js')?'text/javascript':part.endsWith('.css')?'text/css':'text/html').send(await readFile(join(dist,part)));}
  catch{return rep.code(404).send();}
});
const origin=await app.listen({host:'127.0.0.1',port:0});
let browser;
try {
  browser=await chromium.launch({headless:true,...(process.env.PLAYWRIGHT_EXECUTABLE_PATH?{executablePath:process.env.PLAYWRIGHT_EXECUTABLE_PATH}:{}),args:['--disable-background-networking']});
  const ctx=await browser.newContext({locale:'zh-CN',serviceWorkers:'block'}),page=await ctx.newPage();
  const rate=8000,samples=rate*5, wav=Buffer.alloc(44+samples*2);
  wav.write('RIFF');wav.writeUInt32LE(wav.length-8,4);wav.write('WAVEfmt ',8);wav.writeUInt32LE(16,16);
  wav.writeUInt16LE(1,20);wav.writeUInt16LE(1,22);wav.writeUInt32LE(rate,24);wav.writeUInt32LE(rate*2,28);
  wav.writeUInt16LE(2,32);wav.writeUInt16LE(16,34);wav.write('data',36);wav.writeUInt32LE(samples*2,40);
  await ctx.route('**/*',r=>{
    const u=new URL(r.request().url());if(u.origin!==origin)return r.abort();
    // Only the media authorization/stream is substituted; all navigation and preference requests use the real API.
    if(u.pathname==='/api/v1/media/tokens')return r.fulfill({json:{token:'paper-media',expiresAt:Date.now()+60_000}});
    if(u.pathname==='/api/v1/media/paper-media')return r.fulfill({contentType:'audio/wav',body:wav});
    return r.continue();
  });
  const goto=path=>page.goto(origin+path),btn=(name)=>page.getByRole('button',{name,exact:true}).first();
  const link=(href)=>page.locator('a[href='+JSON.stringify(href)+']').filter({visible:true}).first();
  await goto('/library');await page.locator('input[type=password]').fill(token);await btn('登录').click();await link('/discover').waitFor();
  const board=key=>'/rankings?source='+key+'&board=top',picker=page.getByRole('combobox',{name:'当前分区的搜索站点'});
  const searchLink=()=>page.locator('[aria-label="榜单结果"] article a[href^="/search?"]').first();
  const target=async()=>{await searchLink().waitFor();return new URL(await searchLink().getAttribute('href'),origin).searchParams.get('source');};
  async function pick(v){
    const saved=page.waitForResponse(r=>r.url()===origin+'/api/v1/settings'&&r.request().method()==='PATCH');
    await picker.selectOption(v);assert.equal((await saved).status(),200);
  }
  await goto(board('paper_board'));await picker.waitFor();assert.equal(await target(),null);await pick('paper_peer');assert.equal(await target(),'paper_peer');
  let start=calls.length;await searchLink().click();await link('/work/paper_peer/hit').waitFor();
  assert.deepEqual(calls.slice(start).filter(x=>x[1]==='search').map(x=>x[0]),['paper_peer']);
  // On a cold page, rank rows can arrive before the source registry. Never widen a saved target in that gap.
  const listUrl=u=>u.origin===origin && u.pathname==='/api/v1/sources';
  let release;const paused=new Promise(resolve=>{release=resolve;});
  await ctx.route(listUrl,async route=>{await paused;await route.fulfill({status:503,json:{error:{code:'NETWORK',messageKey:'error.network',retryable:true}}});});
  await goto(board('paper_board'));await page.getByRole('heading',{name:'Paper result'}).waitFor();
  assert.equal(await searchLink().count(),0);release();await btn('重试站点').waitFor();assert.equal(await searchLink().count(),0);
  await ctx.unroute(listUrl);await btn('重试站点').click();assert.equal(await target(),'paper_peer');
  await goto(board('blue_board'));await picker.waitFor();assert.equal(await picker.inputValue(),'');await pick('blue_board');
  await goto(board('paper_board'));await picker.waitFor();assert.equal(await picker.inputValue(),'paper_peer');await pick('$first');assert.equal(await target(),'paper_peer');
  const enabled=value=>{records.find(x=>x.source==='paper_peer').enabled=value;db.db.prepare("UPDATE source_registry SET enabled=? WHERE source='paper_peer'").run(value?1:0);};
  enabled(false);await page.reload();assert.equal(await target(),'paper_board');enabled(true);await page.reload();await picker.waitFor();await pick('paper_peer');
  const codeLink=page.getByRole('link',{name:'用编号搜索'}).first();
  await goto('/work/paper_meta/ref');await codeLink.waitFor();assert.equal(new URL(await codeLink.getAttribute('href'),origin).searchParams.get('source'),'paper_peer');
  enabled(false);await page.reload();await codeLink.waitFor();assert.equal(new URL(await codeLink.getAttribute('href'),origin).searchParams.get('source'),null);
  await goto(board('paper_board'));assert.equal(await target(),null);enabled(true);await page.reload();await picker.waitFor();await pick('');assert.equal(await target(),null);
  await goto(board('blue_board'));await picker.waitFor();assert.equal(await picker.inputValue(),'blue_board');
  console.log('PASS category-specific ranking and metadata destinations, cold reads, disabled source and all-site fallback');

  const work='/work/voice_demo/record', watch='/watch/voice_demo/record/',folder=k=>work+'?directory='+k;
  await goto(work);await link(folder('beta')).click();await link(folder('nested')).click();await link(watch+'deep').click();
  const nav=()=>page;
  async function ids(expected) {
    await nav().getByRole('button',{name:'音声目录'}).click();const dlg=page.getByRole('dialog');
    await dlg.getByRole('link',{name:expected[0],exact:true}).waitFor();
    assert.deepEqual(await dlg.getByRole('link').evaluateAll(as=>as.map(a=>decodeURIComponent(new URL(a.href).pathname.split('/').at(-1)))),expected);
    await dlg.getByRole('button',{name:'关闭'}).click();
  }
  await ids(['deep']);await goto(folder('alpha'));await link(watch+'a').click();await page.waitForFunction(()=>document.querySelector('audio')?.duration>=4);
  await page.locator('.media-surface').getByRole('button',{name:'播放',exact:true}).click();await page.waitForFunction(()=>document.querySelector('audio')?.currentTime>.2);
  await ids(['a','b']);const next=nav().getByRole('link',{name:'下一条'});assert.equal(await next.getAttribute('href'),watch+'b');await next.click();
  await nav().getByRole('link',{name:'上一条'}).waitFor();assert.equal(await nav().getByRole('link',{name:'上一条'}).getAttribute('href'),watch+'a');
  assert(await nav().getByRole('button',{name:'下一条'}).isDisabled());
  await goto(folder('beta'));await link(watch+'a2').click();await ids(['a2','a3']);
  db.db.prepare("INSERT INTO chapters(source,work_id,chapter_id,title,sort,node_type,node_metadata_json) VALUES('voice_demo','record','legacy','legacy',0,'audio','{}')").run();
  await goto(watch+'legacy');await ids(['legacy']);
  console.log('PASS playable sibling boundaries, folder isolation, nested folder, unknown parent and WAV clock');

  for(const key of ['paper_board','paper_novel']){
    await goto('/work/'+key+'/ordinary');await page.getByRole('heading',{name:'Book ordinary',exact:true}).first().waitFor();
    const r=await ctx.request.get(origin+'/api/v1/works/'+key+'/ordinary/navigation/ch1'); assert(r.ok());
    const j=await r.json();assert.equal(j.previous,null);assert.equal(j.next.chapterId,'ch2');assert.deepEqual(j.items.map(x=>x.chapterId),['ch1','ch2']);
  }
  console.log('PASS ordinary comic and novel navigation retains order and adjacent chapter');

  db.db.prepare('INSERT OR REPLACE INTO app_settings(key,value_json,updated_at) VALUES(?,?,?)').run('incognito','true',now);
  await goto('/discover');
  await page.getByText('暂无可刷新的推荐',{exact:true}).first().waitFor();
  assert.equal(await btn('刷新推荐').count(),0);
  const search=page.locator('.search-box input:visible').first();
  const before=calls.length;
  await search.fill('Sample Maps');
  await search.press('Enter');
  await page.waitForURL(origin+'/search');
  await page.getByText('Paper result',{exact:true}).first().waitFor();
  assert(calls.slice(before).some(row=>row[1]==='search'));
  await link('/library').click();
  await page.waitForURL(origin+'/library');
  const state=()=>page.evaluate(()=>JSON.stringify([location.href,history.state,sessionStorage.getItem('hp-last-search')]));
  assert(!/Sample/.test(await state()));
  await page.goBack();
  await page.waitForURL(origin+'/search');
  await search.waitFor();
  assert.equal(await search.inputValue(),'');
  assert(!/Sample/.test(await state()));
  console.log('PASS empty discovery and private search history');
} finally {
  await browser?.close();await app.close();db.db.close();await rm(data,{recursive:true,force:true});
}
