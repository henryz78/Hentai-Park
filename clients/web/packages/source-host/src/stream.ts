import https from 'node:https';
import {withDefaultUserAgent} from './user-agent.js';
import {toAbortError} from '@hentai-park/source-contract';
import http from 'node:http';
import dns from 'node:dns/promises';
import net from 'node:net';
import {Readable,Transform,pipeline} from 'node:stream';
import { HostError } from './network-primitives.js';
import { validateNetworkUrl } from './network-target.js';
import { REDIRECT_STATUSES } from './transport-policy.js';
import {pinnedProxyAgent} from './proxy.js';
const lan = new net.BlockList();
lan.addSubnet('10.0.0.0', 8);
lan.addSubnet('172.16.0.0', 12);
lan.addSubnet('192.168.0.0', 16);
lan.addSubnet('fc00::', 7, 'ipv6');
const fakeLan = new net.BlockList();
fakeLan.addSubnet('fdfe:dcba:9876::', 48, 'ipv6');

export function isLanAddress(ip: string) {
  return net.isIP(ip) === 4 ? lan.check(ip) :
    net.isIP(ip) === 6 && /^f[cd]/i.test(ip) && lan.check(ip, 'ipv6') && !fakeLan.check(ip, 'ipv6');
}

async function privateProvider(target: URL, headers: Record<string, string>, loopback: boolean) {
  if (target.username || target.password || target.search || target.hash ||
      (target.protocol === 'http:' && Object.keys(headers).some(key => /authorization|api[-_]?key|token|secret/i.test(key)))) {
    throw new HostError('CONFIG', 'invalid private provider');
  }
  const host = target.hostname.replace(/^\[|\]$/g, '');
  const addresses = await dns.lookup(host, { all: true });
  const permitted = (ip: string) => loopback ? ip === '::1' || net.isIPv4(ip) && ip.startsWith('127.') : isLanAddress(ip);
  if (!addresses.length || !addresses.every(a => permitted(a.address))) {
    throw new HostError('BLOCKED', 'private provider address is outside the permitted network');
  }
  return {target, addresses};
}

/** Server-owned provider stream: explicit Authorization is allowed; no source jar or Cookie is used. */
export async function requestPinnedStream(url:string,options:{method:'GET'|'POST';headers?:Record<string,string>;body?:string;signal?:AbortSignal;followRedirects:false;allowLoopback?:boolean;lanOrigins?:readonly string[];allowHttpsPort?:boolean}):Promise<Response>{
  if(!['GET','POST'].includes(options.method)||options.followRedirects!==false||(options.method==='POST'&&(typeof options.body!=='string'||Buffer.byteLength(options.body)>8*1024*1024))||(options.method==='GET'&&options.body!==undefined))throw new HostError('CONFIG','invalid provider stream request');if(options.signal?.aborted)throw toAbortError(options.signal);
  const headers:Record<string,string>={'accept-encoding':'identity'};for(const [key,value]of Object.entries(options.headers??{})){if(!/^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(key)||typeof value!=='string'||value.length>32768||/[\r\n]/.test(value)||['cookie','host','connection','content-length','transfer-encoding','proxy-authorization'].includes(key.toLowerCase()))throw new HostError('CONFIG','invalid provider stream header');headers[key]=value;}
  let local=false,checked:Awaited<ReturnType<typeof validateNetworkUrl>>;
  const provider = URL.parse(url);
  if (!provider || !['http:', 'https:'].includes(provider.protocol)) throw new HostError('CONFIG','invalid provider URL');
  const loopback = options.allowLoopback === true && ['localhost','127.0.0.1','[::1]'].includes(provider.hostname);
  if (loopback || options.lanOrigins?.includes(provider.origin)) {
    checked = await privateProvider(provider, headers, loopback);
    local = true;
  }
  else if(options.allowHttpsPort===true){let target:URL;try{target=new URL(url);}catch{throw new HostError('CONFIG','invalid provider URL');}if(target.protocol!=='https:'||target.hash)throw new HostError('BLOCKED','provider requires public HTTPS');const publicTarget=new URL(target.href);publicTarget.port='';const verified=await validateNetworkUrl(publicTarget.href,undefined);checked={target,addresses:verified.addresses};}
  else checked=await validateNetworkUrl(url,undefined);
  const {target,addresses}=checked,controller=new AbortController(),signal=options.signal?AbortSignal.any([options.signal,controller.signal]):controller.signal;const timer=setTimeout(()=>controller.abort(new HostError('TIMEOUT','provider stream timeout')),90000);timer.unref();
  const proxyRemote=!local&&addresses[0]?.address==='proxy-remote';
  return new Promise<Response>((resolve,reject)=>{const transport=target.protocol==='http:'?http:https;const request=transport.request(target,{method:options.method,headers:withDefaultUserAgent(headers),servername:net.isIP(target.hostname.replace(/^\[|\]$/g,'')) ? undefined : target.hostname,signal,timeout:90000,agent:local?false:pinnedProxyAgent(target,proxyRemote?undefined:addresses[0]!,signal,90000),...(proxyRemote?{}:{lookup:(_host,value,callback)=>callback(null,value.all?addresses:addresses[0]!.address,addresses[0]!.family)})},response=>{
      const status=response.statusCode??502;if(REDIRECT_STATUSES.has(status)||status>=300&&status<400){response.destroy();request.destroy();clearTimeout(timer);reject(new HostError('BLOCKED','provider stream redirects are disabled'));return;}
      if(status<200||status>599){response.destroy();clearTimeout(timer);reject(new HostError('PARSE','invalid provider response status'));return;}
      const responseHeaders=new Headers();for(let index=0;index<response.rawHeaders.length;index+=2)if(!['set-cookie','connection','transfer-encoding'].includes(response.rawHeaders[index]!.toLowerCase()))responseHeaders.append(response.rawHeaders[index]!,response.rawHeaders[index+1]!);
      if([204,205].includes(status)){response.resume();response.once('end',()=>clearTimeout(timer));response.once('error',()=>clearTimeout(timer));resolve(new Response(null,{status,headers:responseHeaders}));return;}
      let size=0;const limited=new Transform({transform(chunk:Buffer,_encoding,done){size+=chunk.length;done(size>8*1024*1024?new HostError('PARSE','provider stream exceeds limit'):null,chunk);}});limited.once('close',()=>{clearTimeout(timer);controller.abort();});pipeline(response,limited,()=>{});const result=new Response(Readable.toWeb(limited) as ReadableStream<Uint8Array>,{status,headers:responseHeaders});Object.defineProperty(result,'url',{value:target.href});resolve(result);
    });request.on('upgrade',(_response,socket)=>{socket.destroy();clearTimeout(timer);reject(new HostError('BLOCKED','provider stream upgrade is disabled'));});request.on('error',error=>{clearTimeout(timer);reject(options.signal?.aborted?toAbortError(options.signal):controller.signal.aborted?controller.signal.reason:error);});request.on('timeout',()=>request.destroy(new HostError('TIMEOUT','provider stream timeout')));request.end(options.body);});
}
