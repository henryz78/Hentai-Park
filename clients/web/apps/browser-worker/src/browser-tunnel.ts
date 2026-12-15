import http from 'node:http';
import net from 'node:net';
import type dns from 'node:dns/promises';
import {connectPinnedTunnel,hasHttpProxy,hostAllowed,isPrivateAddress,validateNetworkUrl} from '@hentai-park/source-host';

/** 允许页面建立 WebSocket 的声明域名；不提供时全部拒绝。 */
export interface WebSocketPolicy{domains:string[];lookup?:typeof dns.lookup}

// 暂停模式下读满 length 字节，对端提前关闭则失败。
function readBytes(socket:net.Socket,length:number){return new Promise<Buffer>((resolve,reject)=>{
  const done=(chunk?:Buffer)=>{socket.off('readable',attempt).off('end',fail).off('close',fail);if(chunk)resolve(chunk);else reject(Error('socket closed'));};
  const fail=()=>done();
  const attempt=()=>{const chunk=socket.read(length) as Buffer|null;if(chunk)done(chunk.length===length?chunk:undefined);};
  if(!length)return resolve(Buffer.alloc(0));
  if(socket.destroyed)return reject(Error('socket closed'));
  socket.on('readable',attempt).once('end',fail).once('close',fail);attempt();
});}
const socksReply=(status:number)=>Buffer.from([5,status,0,1,0,0,0,0,0,0]);
const listen=(server:net.Server)=>new Promise<number>((resolve,reject)=>{server.once('error',reject);server.listen(0,'127.0.0.1',()=>{server.removeListener('error',reject);const address=server.address();if(!address||typeof address==='string')reject(Error('browser tunnel unavailable'));else resolve(address.port);});});

/** TLS-transparent browser egress. Only hosts/IPs approved at Fetch interception can connect. */
export async function createBrowserTunnel(webSocket?:WebSocketPolicy){
  const approved=new Map<string,{target:URL;address:{address:string;family:number}}>();
  const sockets=new Set<net.Socket>(),controller=new AbortController();
  const server=http.createServer((_request,response)=>{response.writeHead(403);response.end();});
  const track=(socket:net.Socket)=>{sockets.add(socket);socket.on('error',()=>{});socket.once('close',()=>sockets.delete(socket));socket.setTimeout(30000,()=>socket.destroy());};
  const bind=(client:net.Socket,remote:net.Socket)=>{sockets.add(remote);remote.on('error',()=>client.destroy());remote.once('close',()=>{sockets.delete(remote);client.destroy();});client.once('close',()=>remote.destroy());};
  server.on('connection',track);
  server.on('connect',(request,client,head)=>{void(async()=>{
    if(controller.signal.aborted||sockets.size>128)throw Error('closed');
    const target=new URL('https://'+request.url);
    if(target.username||target.password||target.pathname!=='/'||target.search||target.hash||target.port)throw Error('invalid tunnel');
    const entry=approved.get(target.host);if(!entry)throw Error('unapproved tunnel');
    const remote=await connectPinnedTunnel(entry.target,entry.address,controller.signal);
    bind(client as net.Socket,remote);
    if(client.destroyed||controller.signal.aborted){remote.destroy();return;}
    client.write('HTTP/1.1 200 Connection Established\r\n\r\n');if(head.length)remote.write(head);remote.pipe(client);client.pipe(remote);
  })().catch(()=>{if(!client.destroyed)client.end('HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n');});});
  // 只接收 WebSocket 的 SOCKS5 端点：仅放行声明域名的 443 端口，目标地址经公网检查后固定，TLS 仍由浏览器端到端校验。
  const socks=net.createServer(client=>{track(client);void(async()=>{
    if(controller.signal.aborted||sockets.size>128)throw Error('closed');
    const greeting=await readBytes(client,2);
    if(greeting[0]!==5||!(await readBytes(client,greeting[1]!)).includes(0))throw Error('invalid greeting');
    client.write(Buffer.from([5,0]));
    // 只接受带域名的 CONNECT；Chromium 把主机名交给 SOCKS5 端解析。
    const request=await readBytes(client,5);
    if(request[0]!==5||request[1]!==1||request[3]!==3)throw Error('invalid request');
    const tail=await readBytes(client,request[4]!+2);
    const name=tail.subarray(0,request[4]).toString('latin1').toLowerCase(),port=tail.readUInt16BE(request[4]!);
    if(!webSocket||port!==443||!/^[a-z0-9.-]+$/.test(name)||!hostAllowed(name,webSocket.domains)){client.end(socksReply(2));return;}
    const {target,addresses}=await validateNetworkUrl('https://'+name+'/',webSocket.domains,webSocket.lookup);
    client.write(socksReply(0));
    // SOCKS 看不到上层协议，明文 ws 也能指向 443 端口：收到 TLS 握手记录后才连接目标。
    const hello=await readBytes(client,3);
    if(hello[0]!==0x16||hello[1]!==3)throw Error('plaintext refused');
    const remote=await connectPinnedTunnel(target,addresses[0],controller.signal);
    bind(client,remote);
    if(client.destroyed||controller.signal.aborted){remote.destroy();return;}
    // WebSocket 是长连接，建立后放宽空闲回收到登录窗口的最长寿命。
    for(const socket of [client,remote])socket.setTimeout(15*60_000);
    remote.write(hello);remote.pipe(client);client.pipe(remote);
  })().catch(()=>client.destroy());});
  const host='127.0.0.1:'+await listen(server),socksHost='127.0.0.1:'+await listen(socks);
  return {server:'http://'+host,
    /**
     * 浏览器的启动网络参数：请求只能经本隧道离开。Chromium 的分协议规则让 http/https 走 CONNECT 隧道、ws/wss 走
     * socks= 项，因此 WebSocket 在网络层按声明域名放行，Worker 内的连接同样受限。不使用 routeWebSocket：它会替换
     * 页面的 window.WebSocket，Cloudflare 验证识别后无限重置复选框，而且拦不到 Worker。不要改用 PAC：它不受
     * <-loopback> 约束，页面可直连本机回环。
     */
    launchOptions(args:string[]){
      return {args:[...args,'--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1',
        `--proxy-server=http=${host};https=${host};socks=socks5://${socksHost}`,'--proxy-bypass-list=<-loopback>']};
    },
    approve(target:URL,addresses:Array<{address:string;family:number}>){
      // 配置实例 HTTP(S) 代理时，validateNetworkUrl 返回占位地址 proxy-remote，表示由代理远端解析域名；
      // connectPinnedTunnel 已按此处理。占位不是 IP 字面量，必须在检查私网前放行，否则所有浏览器请求都会被拒绝。
      const remote=(value:{address:string})=>value.address==='proxy-remote'&&hasHttpProxy();
      if(target.protocol!=='https:'||target.port||!addresses.length||addresses.some(value=>!remote(value)&&isPrivateAddress(value.address)))throw Error('invalid pinned destination');approved.set(target.host,{target,address:addresses[0]!});},
    async close(){controller.abort();approved.clear();for(const socket of sockets)socket.destroy();await Promise.all([server,socks].map(item=>new Promise<void>(resolve=>item.close(()=>resolve()))));}
  };
}
