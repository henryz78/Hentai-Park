// 根据主文档和导航响应等待验证状态稳定，保留时间将已确认的挑战返回宿主。
import type {Page,Response} from 'playwright';
import {inspectVerificationDocument,responseChallenge} from '@hentai-park/source-host';
import {toAbortError} from '@hentai-park/source-contract';
import {clickChallengeCheckbox} from './challenge-input.js';

export const challengeFailure=(code:string,stage:string)=>Object.assign(new Error('Site verification did not complete'),{
  code, retryable:code==='TIMEOUT',
  details:{reason:code==='BLOCKED'?'FIREWALL_BLOCKED':code==='TIMEOUT'?'RECEIVE_TIMEOUT':'SITE_CHALLENGE',stage},
});

/** Poll observable page state; navigation/context replacement is not proof of completion. */
export async function waitForChallenge(page:Page,response:()=>Response|undefined,signal:AbortSignal,stage:string,deadline:number,challengeDeadlineAt?:number,report?:(stage:'challenge'|'resuming')=>void,readySelector?:string):Promise<void>{
  let challenged=false,navigations=0,lastUrl='',stable='',stableSince=0,attempts=0,lastInput=0,lastScan=0,embeddedSince=0;
  for(;;){
    if(signal.aborted)throw toAbortError(signal);
    if(Date.now()>=deadline)throw challengeFailure(challenged?'CLOUDFLARE':'TIMEOUT',stage);
    try{
      const current=await page.evaluate(inspectVerificationDocument,{readySelector});
      const navigation=response();
      if(navigation&&current.url===navigation.url()){
        const headers=await navigation.allHeaders();
        if(navigation!==response())continue;
        const explicit=responseChallenge({status:navigation.status(),headers,body:current.html,embedded:false});
        const code=explicit??(current.embedded&&![401,402].includes(navigation.status())?'CLOUDFLARE':undefined);
        if(code==='BLOCKED')throw challengeFailure(code,stage);
        if(code){
          if(!challenged)report?.('challenge');
          challenged=true;
          const now = Date.now();
          // 组件仍在页面上不能证明需要人工操作。让页面在原业务时限内继续加载，预留回传时间。
          if (challengeDeadlineAt !== undefined && now >= challengeDeadlineAt - 1000) {
            throw challengeFailure(code,stage);
          }
          const key = current.url + ':' + current.documentId;
          if (key !== lastUrl) {
            lastUrl = key;
            if (++navigations > 4) throw challengeFailure('CLOUDFLARE',stage);
          }
          stable = '';
          // 延长的时间仅观察页面，不增加交互次数，也不重发原请求。
          if (current.embedded && (!explicit || challengeDeadlineAt !== undefined)) {
            if (!embeddedSince) embeddedSince = now;
          }
          const observing = embeddedSince !== 0 && now - embeddedSince >= 10_000;
          if (!observing && attempts < 3 && now - lastInput >= 8000 && now - lastScan >= 500) {
            lastScan = now;
            if (await clickChallengeCheckbox(page,current.url,current.documentId,signal)) {
              attempts++;
              lastInput = Date.now();
            }
          }
        }
        else if(!challenged)return;
        else if(navigation.status()>=400)return; // 认证、限流与拒绝访问由原请求处理。
        else if(current.ready!=='loading'&&current.hasText){const key=current.url+':'+current.documentId;if(key!==stable){stable=key;stableSince=Date.now();}else if(Date.now()-stableSince>=500){report?.('resuming');return;}}
      }
    }catch(error){if(error&&typeof error==='object'&&'code'in error)throw error;if(!(error instanceof Error)||!/Execution context was destroyed|Cannot find context/i.test(error.message))throw error;}
    await new Promise<void>((resolve,reject)=>{const done=()=>{clearTimeout(timer);signal.removeEventListener('abort',cancel);resolve();},cancel=()=>{clearTimeout(timer);signal.removeEventListener('abort',cancel);reject(toAbortError(signal));},timer=setTimeout(done,100);signal.addEventListener('abort',cancel,{once:true});if(signal.aborted)cancel();});
  }
}
