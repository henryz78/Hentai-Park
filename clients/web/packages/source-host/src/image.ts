import { createDecipheriv, createHash } from 'node:crypto';
import type { ImageDecrypt } from '@hentai-park/source-contract';

function filenameKey(url: string | undefined): Buffer {
  if (!url) throw new Error('missing image url');
  const name = new URL(url).pathname.split('/').pop() || '';
  const stem = name.split('.')[0] || '';
  if (!stem) throw new Error('missing image filename');
  return createHash('md5').update(stem, 'utf8').digest();
}

export function decodeImage(input:Uint8Array,decrypt?:ImageDecrypt,url?:string):{bytes:Buffer;mime:string} {
  if(input.byteLength>20*1024*1024)throw Object.assign(new Error('Image exceeds size limit'),{code:'PARSE'});
  const format=(data:Buffer)=>data.subarray(0,8).equals(Buffer.from([137,80,78,71,13,10,26,10]))?'image/png':data[0]===255&&data[1]===216&&data[2]===255?'image/jpeg':['GIF87a','GIF89a'].includes(data.subarray(0,6).toString())?'image/gif':data.subarray(0,4).toString()==='RIFF'&&data.subarray(8,12).toString()==='WEBP'?'image/webp':data.subarray(4,8).toString()==='ftyp'&&['avif','avis'].includes(data.subarray(8,12).toString())?'image/avif':undefined;
  let bytes=Buffer.isBuffer(input)?input:Buffer.from(input.buffer,input.byteOffset,input.byteLength);let mime=format(bytes);
  if(!mime&&decrypt){
    try{
      if(decrypt.type==='aes-cbc'){
        const key=Buffer.from(decrypt.key,'utf8');const iv=Buffer.from(decrypt.iv,'utf8');
        if(![16,24,32].includes(key.length)||iv.length!==16)throw Error();
        const cipher=createDecipheriv(`aes-${key.length*8}-cbc`,key,iv);
        bytes=Buffer.concat([cipher.update(bytes),cipher.final()]);
      }else if(decrypt.type==='aes-cbc-file'){
        const key=filenameKey(url);
        const cipher=createDecipheriv('aes-128-cbc',key,key);
        if(decrypt.padding==='none')cipher.setAutoPadding(false);
        bytes=Buffer.concat([cipher.update(bytes),cipher.final()]);
      }else if(decrypt.type==='aes-ecb'){
        const key=Buffer.from(decrypt.key,'utf8');
        if(![16,24,32].includes(key.length))throw Error();
        const cipher=createDecipheriv(`aes-${key.length*8}-ecb`,key,null);
        if(decrypt.padding==='none')cipher.setAutoPadding(false);
        bytes=Buffer.concat([cipher.update(bytes),cipher.final()]);
      }else if(decrypt.type==='xor'){
        const key=Buffer.from(decrypt.key,'utf8');
        if(!key.length||key.length>256)throw Error();
        if(decrypt.bytes!==undefined){
          if(typeof decrypt.bytes!=='number'||!Number.isSafeInteger(decrypt.bytes)||decrypt.bytes<1||decrypt.bytes>20*1024*1024)throw Error();
          const out=Buffer.from(bytes);
          const length=Math.min(decrypt.bytes,out.length);
          for(let i=0;i<length;i++)out[i]^=key[i%key.length];
          bytes=out;
        }else{
          const clean=bytes.toString('utf8').replace(/\s+/g,'');
          if(!clean)throw Error();
          const decoded=Buffer.from(clean,'base64');
          if(!decoded.length)throw Error();
          const out=Buffer.allocUnsafe(decoded.length);
          for(let i=0;i<decoded.length;i++)out[i]=decoded[i]^key[i%key.length];
          bytes=out;
        }
      }else if(decrypt.type==='base-envelope'){
        const parts=bytes.toString('utf8').trim().split(':');
        if(parts.length!==4||parts[0]!=='base'||!parts[1]||!parts[3])throw Error();
        const key=createHash('sha256').update(parts[1],'utf8').digest();
        const ct=Buffer.from(parts[3].replace(/-/g,'+').replace(/_/g,'/').replace(/=+$/,''),'base64');
        if(!ct.length||ct.length%16!==0)throw Error();
        const cipher=createDecipheriv('aes-256-ecb',key,null);
        bytes=Buffer.concat([cipher.update(ct),cipher.final()]);
      }else{
        throw Error();
      }
      mime=format(bytes);
    }catch{throw Object.assign(new Error('Image decryption failed'),{code:'PARSE'});}
  }
  if(!mime)throw Object.assign(new Error('Image format is invalid'),{code:'PARSE'});
  return {bytes,mime};
}
