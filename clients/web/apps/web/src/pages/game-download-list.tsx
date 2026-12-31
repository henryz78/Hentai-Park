import { useContext, useEffect, useState } from 'react';
import { confirmAction, showToast } from '@hentai-park/design-system';
import { request } from '../api.js';
import { AppNavigate, navigateClick } from '../app/app-context.js';
import { errorMessage } from '../page-ui.js';
import { FileActionsDialog } from '../file-actions-dialog.js';
import { t } from '../i18n.js';

interface GameTask {
  id: string; source: string; work: string; title: string; resource: string; channel: string;
  filename: string; extractionCode: string; archivePassword: string; bytes: number;
  status: 'running' | 'completed' | 'missing' | 'cancelled' | 'failed'; fileUrl?: string;
}

const states = {running:'下载中', completed:'下载完成', missing:'本地文件已被删除', cancelled:'已取消', failed:'下载失败'};

export function GameDownloadList({active, onEmpty}: {active:boolean; onEmpty: (empty: boolean) => void}) {
  const navigate = useContext(AppNavigate);
  const [items,setItems]=useState<GameTask[]>([]);
  const [revision,refresh]=useState(0);
  const [failure,setFailure]=useState('');
  const [sharing,setSharing]=useState<GameTask>();
  const [busy,setBusy]=useState('');
  useEffect(()=>{
    if (!active) return;
    const controller=new AbortController();
    let timer: number | undefined;
    async function load() {
      try {
        const result=await request<{items:GameTask[]}>('/api/v1/game-downloads',{signal:controller.signal});
        if (controller.signal.aborted) return;
        setItems(result.items);setFailure('');onEmpty(!result.items.length);
        if (result.items.some(row=>row.status==='running')) timer=window.setTimeout(()=>void load(),850);
      } catch(err) {if (!controller.signal.aborted) { onEmpty(false); setFailure(errorMessage(err)); }}
    }
    void load();
    return ()=>{controller.abort();window.clearTimeout(timer);};
  },[revision,active,onEmpty]);
  useEffect(() => {
    if (!active) return;
    const visible = () => { if (!document.hidden) refresh(n=>n+1); };
    document.addEventListener('visibilitychange',visible);
    return () => document.removeEventListener('visibilitychange',visible);
  },[active]);
  async function act(task:GameTask,remove:boolean) {
    if (busy) return;
    if (remove && !await confirmAction({title:t('移除任务（保留文件）'),description:task.title+' · '+task.filename,confirmLabel:t('移除')})) return;
    setBusy(task.id);
    try {
      await request('/api/v1/game-downloads/'+task.id+(remove?'':'/cancel'),{method:remove?'DELETE':'POST'});
      refresh(n=>n+1);
    } catch(err) {setFailure(errorMessage(err));}
    finally {setBusy('');}
  }
  async function copy(fileUrl:string) {
    try {await navigator.clipboard.writeText(new URL(fileUrl,location.origin).href);showToast(t('已复制'),'success');}
    catch {setFailure(t('复制失败，请重试'));}
  }
  if (!items.length && !failure) return null;
  return <section aria-label={t('游戏资源')} className="settings-panel">
    <h2>{t('游戏资源')}</h2>
    {failure && <p role="alert">{failure} <button type="button" onClick={()=>refresh(n=>n+1)}>{t('重试')}</button></p>}
    {items.map(task=>{
      const work='/work/'+[task.source,task.work].map(encodeURIComponent).join('/');
      const params=new URLSearchParams({gameResource:task.resource,gameChannel:task.channel});
      return <article key={task.id} className="feed-item" aria-label={task.title+' · '+task.filename}>
        <h3>{task.title}</h3><p>{task.filename} · {t(states[task.status])}</p>
        {task.extractionCode && <p>{t('提取码')} · {task.extractionCode}</p>}
        {task.archivePassword && <p>{t('解压密码')} · {task.archivePassword}</p>}
        <div className="action-row">
          {task.fileUrl && <>
            <a className="primary-link" href={task.fileUrl} download={task.filename}>{t('保存')}</a>
            {task.bytes<=32*1024*1024 ? <button className="plain-tool" onClick={()=>setSharing(task)}>{t('导出游戏文件')}</button> : <span>{t('保存文件后，可从系统下载列表分享。')}</span>}
            <button className="plain-tool" onClick={()=>void copy(task.fileUrl!)}>{t('复制文件路径')}</button>
          </>}
          {task.status==='running' ? <button className="chip" disabled={!!busy} onClick={()=>void act(task,false)}>{t('取消下载')}</button> : <details>
            <summary>{t('更多')}</summary>
            <a className="plain-tool" href={work+'?'+params} onClick={(e)=>navigateClick(e,navigate,work+'?'+params)}>{t('重新下载')}</a>
            <button className="chip danger-action" disabled={!!busy} onClick={()=>void act(task,true)}>{t('移除任务（保留文件）')}</button>
          </details>}
        </div>
      </article>;
    })}
    {sharing && <GameFileShare task={sharing} close={()=>setSharing(undefined)}/>}
  </section>;
}

function GameFileShare({task,close}:{task:GameTask;close:()=>void}) {
  const [loadFile]=useState(()=>(async (signal:AbortSignal)=>{
    const response=await fetch(task.fileUrl!,{signal,credentials:'same-origin'});
    if(!response.ok) throw new Error('file unavailable');
    return new File([await response.blob()],task.filename,{type:'application/octet-stream'});
  }));
  return <FileActionsDialog label={task.filename} shareLabel={t('导出游戏文件')} loadFile={loadFile} close={close}/>;
}
