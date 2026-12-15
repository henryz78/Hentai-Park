import http from 'node:http';
import type net from 'node:net';
import {connectPinnedTunnel,hasHttpProxy,isPrivateAddress} from '@hentai-park/source-host';

/** TLS-transparent browser egress. Only hosts/IPs approved at Fetch interception can connect. */
export async function createBrowserTunnel(){
  const approved=new Map<string,{target:URL;address:{address:string;family:number}}>();
  const sockets=new Set<net.Socket>(),controller=new AbortController();
  const server=http.createServer((_request,response)=>{response.writeHead(403);response.end();});
  server.on('connection',socket=>{sockets.add(socket);socket.on('error',()=>{});socket.once('close',()=>sockets.delete(socket));socket.setTimeout(30000,()=>socket.destroy());});
  server.on('connect',(request,client,head)=>{void(async()=>{
    if(controller.signal.aborted||sockets.size>128)throw Error('closed');
    const target=new URL('https://'+request.url);
    if(target.username||target.password||target.pathname!=='/'||target.search||target.hash||target.port)throw Error('invalid tunnel');
    const entry=approved.get(target.host);if(!entry)throw Error('unapproved tunnel');
    const remote=await connectPinnedTunnel(entry.target,entry.address,controller.signal);
    sockets.add(remote);remote.on('error',()=>client.destroy());remote.once('close',()=>{sockets.delete(remote);client.destroy();});client.once('close',()=>remote.destroy());
    if(client.destroyed||controller.signal.aborted){remote.destroy();return;}
    client.write('HTTP/1.1 200 Connection Established\r\n\r\n');if(head.length)remote.write(head);remote.pipe(client);client.pipe(remote);
  })().catch(()=>{if(!client.destroyed)client.end('HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n');});});
  await new Promise<void>((resolve,reject)=>{server.once('error',reject);server.listen(0,'127.0.0.1',()=>{server.removeListener('error',reject);resolve();});});
  const address=server.address();if(!address||typeof address==='string')throw Error('browser tunnel unavailable');
  const host='127.0.0.1:'+address.port;
  return {server:'http://'+host,
    /**
     * 浏览器的启动网络参数：请求只能经本隧道离开。allowWebSockets 时调用方必须自行用 routeWebSocket 逐个审批。
     * 否则在网络层拒绝全部 WebSocket：Chromium 的分协议规则让 ws/wss 优先走 socks= 项，这里指回本隧道端口，
     * HTTP 服务不会完成 SOCKS 握手。不使用 routeWebSocket，它会替换页面的 window.WebSocket，Cloudflare 验证
     * 识别后无限重置复选框，而且拦不到 Worker。不要改用 PAC：它不受 <-loopback> 约束，页面可直连本机回环。
     */
    launchOptions(args:string[],allowWebSockets=false){
      const base=[...args,'--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1'];
      return allowWebSockets?{proxy:{server:'http://'+host,bypass:'<-loopback>'},args:base}:
        {args:[...base,`--proxy-server=http=${host};https=${host};socks=socks5://${host}`,'--proxy-bypass-list=<-loopback>']};
    },
    approve(target:URL,addresses:Array<{address:string;family:number}>){
      // 配置实例 HTTP(S) 代理时，validateNetworkUrl 返回占位地址 proxy-remote，表示由代理远端解析域名；
      // connectPinnedTunnel 已按此处理。占位不是 IP 字面量，必须在检查私网前放行，否则所有浏览器请求都会被拒绝。
      const remote=(value:{address:string})=>value.address==='proxy-remote'&&hasHttpProxy();
      if(target.protocol!=='https:'||target.port||!addresses.length||addresses.some(value=>!remote(value)&&isPrivateAddress(value.address)))throw Error('invalid pinned destination');approved.set(target.host,{target,address:addresses[0]!});},
    async close(){controller.abort();approved.clear();for(const socket of sockets)socket.destroy();await new Promise<void>(resolve=>server.close(()=>resolve()));}
  };
}
