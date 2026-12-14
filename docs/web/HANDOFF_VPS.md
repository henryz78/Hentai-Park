# VPS 实测交接（临时文件）

本文件只用于把 Web 站点稳定性排查交给在 VPS 上实测的会话，验证完成后应删除。文件里不含任何登录信息；VPS 地址和账号由用户在对话中提供，不得写入仓库。

## 目标

让 Web 端尽量多的站点稳定运行。已确认的问题：部分站点要求 Cloudflare 验证，手动点击后页面短暂加载又要求再点，无限循环。需要在真实的 VPS 出口上判断这是机房 IP 的问题，还是代码里仍有可改之处。

## 运行约束

- 服务只在 VPS 上运行，不要在用户本机启动任何服务。
- 通过 SSH 操作 VPS。不要把密码、私钥、代理配置里的证书写入仓库、提交信息或日志。
- 保留 TLS 校验、源隔离、跨域重定向限制和 Cookie 分区；不要放宽或关闭。
- 复现脚本和抓取结果只放在被 Git 忽略的根目录 `test/`。
- 沙箱里不能判断真实 IP 行为：那里每个新连接的出口 IP 都不同（同一连接内不变），Cloudflare 验证跨连接必然失败，所以那里的 Cloudflare 结果不能当结论。

## 当前分支已包含的修复

| 提交 | 内容 | 已验证 |
|---|---|---|
| `4942df3` | 验证和浏览器模式改用完整 Chromium，UA 使用冻结的 `Chrome/<主版本>.0.0.0` | 同一环境对比：83 个站点首页通过，旧方案 76 个 |
| `773862a` | 配置了 HTTP 代理时，浏览器隧道放行 `proxy-remote` 占位地址 | 修复前所有浏览器模式站点都报 `PARSE` |
| `f868c3b` | gelbooru 标题过长导致整页 `PARSE` | 默认推荐返回 42 条 |
| `58e8094` | fansly 标题含换行导致整页 `PARSE` | 推荐、详情、搜索通过 |
| `8c63800` | metadata-javdb 评分文本非数字导致详情 `PARSE` | 详情、搜索、磁链通过 |

`773862a` 改动了浏览器隧道的目标地址检查，属于安全相关代码，请复核。

## 待办

1. 在 VPS 上按 [部署说明](../../clients/web/DEPLOYMENT.md) 部署本分支，不使用 Docker 时需要 Node 24.22.3 及以上。
2. 打开验证窗口复现循环：nhentai、jm、supjav、cycg 在沙箱里表现一致（复选框打勾，随后变成 Verifying，再重置）。记录 VPS 上是否同样循环，以及画面停在哪一步。
3. 若循环，用 `WEB_HTTP_PROXY` 换出口再试，需要内网代理时再加 `WEB_HTTP_PROXY_ALLOW_LOCAL=true`。用户手上有一个韩国家宽的 OpenVPN 志愿者节点（VPN Gate），通过 Mihomo 在 VPS 本地提供 `127.0.0.1:7890`。该节点只作诊断，随时可能下线；配置文件由用户提供，不要提交。
4. 对比有无代理的结果，确认 Cloudflare 验证类站点能否通过。
5. 回归检查：跑一遍全站流程（下方说明），重点看之前非 Cloudflare 的失败是否仍然只剩环境相关项。

## 其他已知情况

- 在沙箱里归类为环境原因的：redgifs（令牌绑定取令牌时的 IP，沙箱出口 IP 逐连接变化）、ixxx 与 tikporn（实为 Cloudflare 拦截）、koreanbj_recording（沙箱防火墙拒绝）。这些需要在 VPS 上重测，不要凭沙箱结果判断。
- 未排查：catalog-mgs、catalog-fc2、missav、porn91、jable、literotica 的 Cloudflare 或验证状态，取决于出口 IP。
- 验证窗口同时最多 6 个，未关闭的窗口 15 分钟后才过期，测试结束要主动关闭。

## 观察验证窗口的脚本

保存为 `test/verify-loop.mjs`（该目录被 Git 忽略）。用法：`node test/verify-loop.mjs <站点> <秒数> [x,y@秒 ...]`，例如 `node test/verify-loop.mjs nhentai 60 45,337@14`。它会开窗口、定时截图并轮询状态，在指定时间点击，结束时尝试完成并关闭窗口。服务需运行在 `127.0.0.1:8787`，且已确认年龄设置。

```js
import {writeFileSync,mkdirSync} from 'node:fs';
const B='http://127.0.0.1:8787',[source,secs='60',...clicks]=process.argv.slice(2),out=process.env.OUT||'/tmp/vl';mkdirSync(out,{recursive:true});
let cookie='';const hdr=(h={})=>({cookie,Origin:B,...h});
const sess=await fetch(B+'/api/v1/session');cookie=sess.headers.getSetCookie().map(c=>c.split(';')[0]).join('; ');const csrf=(await sess.json()).csrfToken;
const post=(p,b)=>fetch(B+p,{method:'POST',headers:hdr({'x-csrf-token':csrf,'content-type':'application/json'}),body:JSON.stringify(b)});
const c=await post(`/api/v1/sources/${source}/verify-browser`,{requestKey:'vl-'+Date.now()});const j=await c.json();if(!j.loginId){console.log('create failed',JSON.stringify(j));process.exit(1)}
const id=j.loginId;console.log('window',id);
const plan=clicks.map(s=>{const[m,t]=s.split('@');const[x,y]=m.split(',').map(Number);return{x,y,t:Number(t),done:false}});
const t0=Date.now();let n=0;
while((Date.now()-t0)/1000<Number(secs)){
  const t=((Date.now()-t0)/1000).toFixed(0);
  for(const p of plan)if(!p.done&&Number(t)>=p.t){p.done=true;const r=await post(`/api/v1/source-logins/${id}/control`,{action:'click',x:p.x,y:p.y});console.log(`t=${t}s click(${p.x},${p.y}) ->`,r.status)}
  const f=await fetch(B+`/api/v1/source-logins/${id}/frame`,{headers:hdr()});
  if(f.ok){writeFileSync(`${out}/f${String(n).padStart(3,'0')}_${t}s.jpg`,Buffer.from(await f.arrayBuffer()))}
  const s=await fetch(B+`/api/v1/source-logins/${id}/status`,{headers:hdr()});const st=await s.json().catch(()=>({}));
  console.log(`t=${t}s frame=${f.status} status=${JSON.stringify(st).slice(0,260)}`);n++;
  await new Promise(r=>setTimeout(r,4000));
}
const done=await post(`/api/v1/source-logins/${id}/complete`,{});console.log('complete ->',done.status,(await done.text()).slice(0,200));
const del=await fetch(B+`/api/v1/source-logins/${id}`,{method:'DELETE',headers:hdr({'x-csrf-token':csrf})});console.log('close ->',del.status);
```

复选框在 960×540 画面里的位置约为 (45, 337)；不同站点可能不同，先截图确认。

## 全站流程检查

仓库的 `test/` 里没有现成的全站脚本。思路：对每个站点依次请求推荐、详情、搜索，记录错误码和 `details.reason`，把 `PARSE`、`VERIFY`、`TIMEOUT`、`BLOCKED` 等分开统计。年龄确认用 `PATCH /api/v1/settings`，请求需要 `Origin` 和 `x-csrf-token`。

## 检查清单

- [ ] VPS 上服务启动，出口 IP 已确认
- [ ] 至少四个循环站点在 VPS 上的表现已记录
- [ ] 换出口后的对比已记录
- [ ] 本文件在任务完成后已删除
