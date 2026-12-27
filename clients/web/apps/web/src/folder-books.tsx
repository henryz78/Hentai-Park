import { useEffect, useRef, useState } from 'react';
import { confirmAction } from '@hentai-park/design-system';
import { t } from './i18n.js';
import { useSharedState } from './native.js';
import { uuid } from './uuid.js';

type Directory = FileSystemDirectoryHandle & {
  requestPermission(options:{mode:'read'}):Promise<PermissionState>;
  values():AsyncIterableIterator<Directory|FileSystemFileHandle>;
};
type Root = {id:string; name:string; handle?:Directory; positions:Map<string,string>};
type Page = {name:string; read:()=>Promise<File>};
type Book = {name:string; pages:Page[]};
const imageName = /\.(jpe?g|png|webp|gif|avif|bmp)$/i;
const compare = (a:{name:string},b:{name:string})=>a.name.localeCompare(b.name,undefined,{numeric:true});

async function storage(action:'list'|'put'|'delete',root?:Root):Promise<Root[]> {
  return new Promise((resolve,reject)=>{
    const open=indexedDB.open('park-readonly-folders',1);
    open.onupgradeneeded=()=>open.result.createObjectStore('folders',{keyPath:'id'});
    open.onerror=()=>reject(open.error);
    open.onsuccess=()=>{
      const db=open.result;
      const tx=db.transaction('folders',action==='list'?'readonly':'readwrite');
      const store=tx.objectStore('folders');
      tx.onabort=()=>reject(tx.error);
      try {
        if(action==='put')store.put(root);
        if(action==='delete'&&root)store.delete(root.id);
        const read=store.getAll();
        tx.oncomplete=()=>resolve(read.result);
      } catch(e){reject(e);}
      finally {db.close();}
    };
  });
}

export function FolderBooks(){
  const {incognito}=useSharedState();
  const [roots,setRoots]=useState<Root[]>([]);
  const [selected,select]=useState<Root>();
  const [books,setBooks]=useState<Book[]>([]);
  const [current,setCurrent]=useState<{book:Book; index:number}>();
  const [url,setUrl]=useState('');
  const [error,setError]=useState('');
  const [busy,setBusy]=useState(false);
  const epoch=useRef(0);
  const filesInput=useRef<HTMLInputElement>(null);
  const reselect=useRef<Root | undefined>(undefined);
  const picker=(window as Window & {showDirectoryPicker?:(o:{mode:'read'})=>Promise<Directory>}).showDirectoryPicker;
  const failed=()=>setError(t('请重新选择文件夹以授予读取权限'));
  useEffect(()=>{
    const generation=++epoch.current;
    setRoots([]);select(undefined);setCurrent(undefined);setBooks([]);setBusy(false);
    if(!incognito)void storage('list').then(rows=>{if(epoch.current===generation)setRoots(rows);}).catch(failed);
    return ()=>{++epoch.current;};
  },[incognito,picker]);

  async function refresh(previous?:Root){
    if(busy)return;
    if(!picker || (previous && !previous.handle)){
      reselect.current=previous;
      filesInput.current?.click();
      return;
    }
    const generation=++epoch.current;
    setBusy(true);setError('');setCurrent(undefined);setBooks([]);select(undefined);
    try{
      const handle=previous?.handle??await picker.call(window,{mode:'read'});
      if(previous && await handle.requestPermission({mode:'read'})!=='granted')throw Error();
      let found=previous;
      if(!found)for(const root of roots)if(await root.handle?.isSameEntry(handle)){found=root;break;}
      const root=found??{id:uuid(),name:handle.name,handle,positions:new Map<string,string>()};
      const list:Book[]=[];
      for await(const child of handle.values()){
        if(epoch.current!==generation)return;
        if(child.kind!=='directory')continue;
        const pages:Page[]=[];
        for await(const file of child.values()){
          if(file.kind==='file'&&imageName.test(file.name))pages.push({name:file.name,read:()=>file.getFile()});
        }
        if(pages.length)list.push({name:child.name,pages:pages.sort(compare)});
      }
      if(generation!==epoch.current)return;
      select(root);setBooks(list.sort(compare));
      if(!found&&!incognito)setRoots(await storage('put',root));
    }catch(e){if((e as Error).name!=='AbortError')failed();}
    finally{if(generation===epoch.current)setBusy(false);}
  }

  async function reopen(files:FileList){
    const previous=reselect.current;
    reselect.current=undefined;
    const generation=++epoch.current;
    const groups=new Map<string,Page[]>();
    let name='';
    for(const f of Array.from(files)){
      const parts=f.webkitRelativePath.split('/');
      if(parts.length!==3||!imageName.test(f.name))continue;
      name=parts[0];
      const pages=groups.get(parts[1])??[];
      pages.push({name:f.name,read:async()=>f});
      groups.set(parts[1],pages);
    }
    setCurrent(undefined);setError('');
    if(!name || (previous && name!==previous.name)){
      failed();
      return;
    }
    // Only restore progress for a reference the reader explicitly selected.
    const root=previous??{id:uuid(),name,positions:new Map<string,string>()};
    select(root);
    setBooks([...groups].map(([name,pages])=>({name,pages:pages.sort(compare)})).sort(compare));
    if(!incognito&&!previous){
      setBusy(true);
      try {
        const list=await storage('put',root);
        if(generation===epoch.current)setRoots(list);
      } catch { if(generation===epoch.current)failed(); }
      finally { if(generation===epoch.current)setBusy(false); }
    }
  }

  useEffect(()=>{
    let active=true;
    let src='';
    setUrl('');
    if(current && selected){
      const {book,index}=current;
      const file=book.pages[index];
      void file.read().then(blob=>{
        if(!active)return;
        src=URL.createObjectURL(blob);
        setUrl(src);
      }).catch(failed);
    }
    return ()=>{active=false;if(src)URL.revokeObjectURL(src);};
  },[current,selected]);

  async function remove(root:Root){
    if(!(await confirmAction({
      title: t('移除文件夹引用和阅读进度？原文件会保留。'),
      confirmLabel: t('移除'),
      danger: true,
    })))return;
    setBusy(true);
    try{
      if(selected?.id===root.id){setCurrent(undefined);select(undefined);setBooks([]);}
      setRoots(await storage('delete',root));
    }catch{failed();}finally{setBusy(false);}
  }

  return <section className="settings-panel">
    <h2>{t('只读文件夹')}</h2>
    <p>{t('选择漫画所在的父文件夹，每个子文件夹为一本漫画。')}</p>
    <button type="button" className="chip" disabled={busy} onClick={()=>void refresh()}>{t('添加文件夹')}</button>
    {(!picker || roots.some(r=>!r.handle))&&<p>{t('请重新选择文件夹以授予读取权限')}</p>}
    <input ref={filesInput} type="file" hidden multiple {...{webkitdirectory:''}}
      onChange={e=>{if(e.target.files?.length)void reopen(e.target.files);e.target.value='';}}/>
    {error&&<p role="alert">{error}</p>}
    {busy&&<p>{t('加载中…')}</p>}
    {roots.map(root=><div className="action-row" key={root.id}>
      <button className="chip" disabled={busy} onClick={()=>void refresh(root)}>{root.name} · {t('刷新')}</button>
      <button className="chip" disabled={busy} onClick={()=>void remove(root)}>{t('移除')}</button>
    </div>)}
    {selected&&!current&&!busy&&<div className="action-row">
      {!books.length&&t('这一章没有图片')}
      {books.map(book=><button key={book.name} className="chip" onClick={()=>setCurrent({book,index:Math.max(0,book.pages.findIndex(p=>p.name===selected.positions.get(book.name)))})}>{book.name} · {book.pages.length}</button>)}
    </div>}
    {current&&selected&&<>
      <div className="action-row">
        <button className="chip" onClick={()=>setCurrent(undefined)}>{t('返回')}</button>
        <button className="chip" disabled={!current.index} onClick={()=>setCurrent({...current,index:current.index-1})}>{t('上一页')}</button>
        <span>{current.index+1} / {current.book.pages.length}</span>
        <button className="chip" disabled={current.index+1===current.book.pages.length} onClick={()=>setCurrent({...current,index:current.index+1})}>{t('下一页')}</button>
      </div>
      {url&&<img src={url} alt={current.book.name} style={{display:'block',maxWidth:'100%',maxHeight:'78dvh',margin:'auto'}} onError={failed} onLoad={()=>{
        selected.positions.set(current.book.name,current.book.pages[current.index].name);
        if(!incognito)void storage('put',selected).catch(failed);
      }}/>}
    </>}
  </section>;
}
