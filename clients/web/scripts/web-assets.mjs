import {readFile,readdir,writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {promisify} from 'node:util';
import {brotliCompress,brotliCompressSync,constants,gunzipSync,gzip,gzipSync} from 'node:zlib';

const suffixes={br:'.br',gzip:'.gz'};
/** 浏览器支持的最佳压缩方式。明文 HTTP 访问时浏览器只声明 gzip，所以两种都要有。 */
export function acceptedEncoding(header='') {
  const offers=header.toLowerCase().split(',').map(item=>item.split(';').map(part=>part.trim()));
  return ['br','gzip'].find(name=>offers.some(([offer,...params])=>offer===name&&!params.some(param=>/^q=0(?:\.0*)?$/.test(param))));
}

/** 构建时预压缩脚本和样式，运行时不再花 CPU。 */
export async function compressWebAssets(root) {
  for(const name of await readdir(root,{recursive:true})) {
    if(!/\.(?:js|css)$/.test(name))continue;
    const body=await readFile(join(root,name));
    await writeFile(join(root,name+suffixes.br),brotliCompressSync(body));
    await writeFile(join(root,name+suffixes.gzip),gzipSync(body,{level:9}));
  }
}

/** 已预压缩的文件内存中只留压缩版；个别不支持压缩的客户端取用时再解开。 */
export function webAsset(files,name,accept) {
  const encoding=acceptedEncoding(accept),packed=encoding&&files.get(name+suffixes[encoding]);
  if(packed)return {body:packed,encoding};
  const gz=files.get(name+suffixes.gzip);
  return {body:gz?gunzipSync(gz):files.get(name)};
}

const encoders={
  br:body=>promisify(brotliCompress)(body,{params:{[constants.BROTLI_PARAM_QUALITY]:4}}),
  gzip:promisify(gzip),
};
/** 压缩较大的 JSON 响应。站点清单等列表可小到原来的八分之一；事件流和媒体不是字符串，不经过这里。 */
export async function compressJson(request,reply,payload) {
  if(typeof payload!=='string'||payload.length<1400||reply.hasHeader('content-encoding')||
    !String(reply.getHeader('content-type')).startsWith('application/json'))return payload;
  reply.header('vary','accept-encoding');
  const encoding=acceptedEncoding(request.headers['accept-encoding']);
  if(!encoding)return payload;
  const body=await encoders[encoding](payload);
  reply.header('content-encoding',encoding).removeHeader('content-length');
  return body;
}

/** Pin one complete build for the lifetime of a server. Lazy chunks and workers
 * must remain available to pages already opened while the workspace rebuilds. */
export async function loadWebAssets(root) {
  const files=new Map();
  async function visit(relative='') {
    const entries=await readdir(join(root,relative),{withFileTypes:true}),names=new Set(entries.map(entry=>entry.name));
    for(const entry of entries) {
      const name=relative?relative+'/'+entry.name:entry.name;
      if(entry.isDirectory())await visit(name);
      else if(entry.isFile()&&!(names.has(entry.name+suffixes.br)&&names.has(entry.name+suffixes.gzip)))files.set(name,await readFile(join(root,name)));
    }
  }
  await visit();
  if(!files.has('index.html'))throw new Error('Web build is missing index.html');
  return files;
}
