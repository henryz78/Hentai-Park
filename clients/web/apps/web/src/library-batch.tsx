import { uuid } from './uuid.js';
import { useContext, useId, useRef, useState } from 'react';
import { CategoryCatalog } from './app/app-context.js';
import { errorMessage } from './page-ui.js';
import {api,allPages,request,type LibraryEntry} from './api.js';
import {t} from './i18n.js';

async function allWorkChapters(item:LibraryEntry){
 const pending:Array<string|undefined>=[undefined],visited=new Set<string>(),chapters:Awaited<ReturnType<typeof api.chapters>>['items']=[];
 while(pending.length){
  const directoryId=pending.shift();
  const directory=await allPages(params=>api.chapters(item.source,item.workId,{...params,directoryId}));
  for(const chapter of directory){
   if(chapter.nodeType==='directory'){
    if(visited.has(chapter.chapterId)||visited.size>=1000)throw new Error(t('操作未完成，请重试。'));
    visited.add(chapter.chapterId);pending.push(chapter.chapterId);
   }else chapters.push(chapter);
  }
 }
 return chapters;
}

export function LibraryBatch({ items, onComplete, incognito, busy, setBusy }: {
  incognito: boolean;
  busy: boolean;
  setBusy: (busy: boolean) => void;
  items: LibraryEntry[];
  onComplete: (failed: LibraryEntry[]) => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const titleId = useId();
  const categories = useContext(CategoryCatalog);
  const [checked, setChosen] = useState<string[]>([]);
  const chosen = checked.filter(id => Object.hasOwn(categories.names, id));
  const [name, setName] = useState('');
  const [error, setError] = useState('');
  const [snapshot, setSnapshot] = useState('');
  const identity = JSON.stringify(items.map(item => [item.source, item.workId, item.version]));
  const changed = snapshot !== identity;
  const canSave = !busy && !changed && !categories.error && !categories.loading && chosen.length > 0 &&
    items.some(item => chosen.some(id => !item.categoryIds.includes(id)));

  const createCategory = async () => {
    if (busy || !name.trim()) return;
    setBusy(true);
    setError('');
    try {
      const created = await request<{ id: string }>('/api/v1/categories', {
        method: 'POST', body: JSON.stringify({ name: name.trim(), requestKey: uuid() }),
      });
      setChosen(value => [...value, created.id]);
      setName('');
      categories.retry();
    } catch (reason) {
      setError(errorMessage(reason));
    } finally {
      setBusy(false);
    }
  };

  const run=async(action:'category'|'read')=>{
  if (busy || !items.length || (action === 'read' ? incognito : !canSave)) return;
  setBusy(true);setError('');
  const failed:LibraryEntry[]=[];
  for(const item of items){
   try{
    if (action === 'category') {
      if (chosen.every(id => item.categoryIds.includes(id))) continue;
      await api.setLibrary({ source: item.source, workId: item.workId,
        categoryIds: [...new Set([...item.categoryIds, ...chosen])], version: item.version });
    }
    else{
     const chapters=await allWorkChapters(item);
     const eligible=chapters.filter(chapter=>chapter.nodeType!=='other'&&chapter.readState!=='read');
     for(let offset=0;offset<eligible.length;offset+=200){
      const batch=eligible.slice(offset,offset+200);
      await request('/api/v1/works/'+encodeURIComponent(item.source)+'/'+encodeURIComponent(item.workId)+'/chapters/read-state',{method:'POST',body:JSON.stringify({chapters:batch.map(chapter=>({chapterId:chapter.chapterId,version:chapter.version})),readState:'read',requestKey:uuid()})});
     }
    }
   }catch{failed.push(item);}
  }
  onComplete(failed);window.dispatchEvent(new Event('hp:invalidate'));
  if (failed.length) {
    setSnapshot(JSON.stringify(failed.map(item => [item.source, item.workId, item.version])));
    setError(t('部分操作失败，失败项仍处于选中状态。'));
  } else dialog.current?.close();
  setBusy(false);
 };
  return <>
    <button className="chip" disabled={busy} onClick={() => {
      setChosen([]);
      setName('');
      setError('');
      setSnapshot(identity);
      dialog.current?.showModal();
    }}>{t('分类')}</button>
    <button className="chip" disabled={busy || incognito} onClick={() => void run('read')}>{t('标为已读')}</button>
    {incognito && <span className="muted">{t('无痕模式下无法更改已读状态')}</span>}
    <dialog ref={dialog} className="collection-dialog" aria-labelledby={titleId}
      onCancel={event => { if (busy) event.preventDefault(); }}>
      <h2 id={titleId}>{t('选择分类')} · {t('已选 {value0}', { value0: items.length })}</h2>
      <fieldset disabled={busy || changed}>
        <legend className="sr-only">{t('选择分类')}</legend>
        {categories.loading ? <p role="status">{t('正在读取分类…')}</p> : categories.error ? (
          <p role="alert">{errorMessage(categories.error)}
            <button type="button" className="chip" onClick={categories.retry}>{t('重试')}</button>
          </p>
        ) : !categories.items.length && <p>{t('还没有分类，创建后可在作品中归类。')}</p>}
        {categories.items.map(({ id, name }) => <label key={id}>
          <input type="checkbox" checked={chosen.includes(id)} onChange={event => {
            const checked = event.currentTarget.checked;
            setChosen(current => checked ? [...current, id] : current.filter(value => value !== id));
          }} />
          {name}
        </label>)}
      </fieldset>
      <form className="form-row" onSubmit={event => { event.preventDefault(); void createCategory(); }}>
        <label>{t('新分类名称')}
          <input value={name} maxLength={128} disabled={busy || changed} onChange={event => setName(event.currentTarget.value)} />
        </label>
        <button className="chip" disabled={busy || changed || !name.trim()}>{t('创建分类')}</button>
      </form>
      {changed && !busy && <p role="status">{t('选择已变化，请重新确认。')}</p>}
      {error && <p role="alert">{error}</p>}
      <div className="action-row collection-dialog-actions">
        <button className="chip" disabled={busy} onClick={() => dialog.current?.close()}>{t('取消')}</button>
        <button className="primary-link" disabled={!canSave} onClick={() => void run('category')}>{t('保存分类')}</button>
      </div>
    </dialog>
    {error && !dialog.current?.open && <p role="alert">{error}</p>}
  </>;
}
