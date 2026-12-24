import {
  // 根据文件头区分加密归档和旧格式。
  encryptedBackup,
  // 导出时在服务端加密，防止明文凭据进入下载响应。
  sealBackup,
  // 预览与正式恢复走同一个认证解密入口。
  openBackup,
} from './backup-encryption.js';
// 待恢复的站点账号和配置与宿主文件共享卷外密钥，按字段及站点隔离。
import {volumeKey} from './data-key.js';
import {validatePrivateState} from '@hentai-park/source-host';
import { exportBackup, importBackup, previewBackupImport, preparePrivateBackup, encodeParkbak, normalizeIncomingBackup } from './backup.js';
import type { FastifyInstance, FastifyRequest } from 'fastify';
import type { AppDatabase } from './database.js';
import type { SourceOperations } from './source-operations.js';
import type { registerSpecialRoutes } from './special-content.js';
import { appendEvent, bad, bodyObject, HttpError, idempotent, queryObject, type Row } from './route-contract.js';

interface BackupContext {
  db: AppDatabase;
  sourceOperations?: SourceOperations;
  connections?: ReturnType<typeof registerSpecialRoutes>['connections'];
  snapshotSourceSettings: () => Promise<Record<string, {settings: Row; updatedAt: string}> | undefined>;
  invalidateHome: () => void;
}

export function registerBackupRoutes(
  router: FastifyInstance, {db, sourceOperations, connections, snapshotSourceSettings, invalidateHome}: BackupContext,
) {
  const buildBackupPayload = async (include?: string[], protectedFile=false) => {
    if(!protectedFile&&include?.some(name=>['accounts','cookies','tavernConnectionSecrets'].includes(name)))
      throw bad('Encrypted backup required');
    let snapshots:Record<string,Row>|undefined;
    if(sourceOperations&&(include?.includes('accounts')||include?.includes('cookies'))){snapshots={};for(const row of db.db.prepare('SELECT source,account_json FROM source_accounts').all())snapshots[String(row.source)]=JSON.parse(volumeKey(db.db).open('account_json:'+row.source,String(row.account_json)));for(const record of sourceOperations.host.registry.list()){const state=await sourceOperations.host.exportPrivateState(record.source,{includeAccounts:include.includes('accounts'),includeCookies:include.includes('cookies')});snapshots[record.source]={...state,...snapshots[record.source]};}}
    const settingsSnapshots=(!include||include.includes('sourceSettings'))?await snapshotSourceSettings():undefined;
    const backup=exportBackup(db.db,include,snapshots,settingsSnapshots,include?.includes('tavernConnectionSecrets')?await connections?.exportSecrets():undefined);
    if(Buffer.byteLength(JSON.stringify(backup))>128*1024*1024-4096)throw Object.assign(bad('Backup exceeds 128MiB; export fewer partitions'),{statusCode:413});
    return backup;
  };
  router.post('/backup/export',async(request)=>{const body=bodyObject(request.body,true);if(body.include!==undefined&&(!Array.isArray(body.include)||body.include.some(value=>typeof value!=='string')))throw bad('include is invalid');return buildBackupPayload(body.include as string[]|undefined);});
  router.get('/backup/export-file',async(request,reply)=>{const q=queryObject(request);const include=typeof q.include==='string'&&q.include?q.include.split(','):undefined;const backup=await buildBackupPayload(include);const buf=encodeParkbak(backup);const stamp=new Date().toISOString().slice(0,10);return reply.type('application/gzip').header('content-disposition',`attachment; filename="hentai-park-${stamp}.parkbak"`).send(buf);});
  router.post('/backup/export-file',async(request,reply)=>{
    const body=bodyObject(request.body);
    const {include,password,format}=body;
    if(!Array.isArray(include)||include.some(name=>typeof name!=='string')||!['parkbak','json'].includes(String(format)))throw bad('Invalid backup options');
    const encrypt=typeof password==='string'&&password.length>0;
    if(!encrypt&&(body.plaintext!==true||password!==undefined))throw bad('Backup password required');
    const backup=await buildBackupPayload(include,encrypt);
    const data=format==='parkbak'?encodeParkbak(backup):Buffer.from(JSON.stringify(backup));
    const bytes=encrypt?await sealBackup(data,format==='parkbak'?'parkbak':'json',password):data;
    if(bytes.length>128*1024*1024-4096)throw new HttpError(413,'BAD_REQUEST','Backup too large','validation');
    return reply.type('application/octet-stream').header('cache-control','private, no-store').send(bytes);
  });
  const connectionSecrets=async(backup:unknown)=>{const rows=bodyObject(backup).tavernConnectionSecrets;if(rows===undefined)return undefined;if(!connections){if(Array.isArray(rows)&&rows.length===0)return [];throw bad('Model credential storage is unavailable');}return connections.prepareEncryptedSecrets(rows);};
  const unpackIncomingBackup=async(request:FastifyRequest)=>{
    if(Buffer.isBuffer(request.body)){return {body:{requestKey:request.headers['idempotency-key']},normalized:normalizeIncomingBackup(request.body,db.db)};}
    const body=bodyObject(request.body);
    if(typeof body.parkbakBase64==='string'){
      let bytes:Buffer=Buffer.from(body.parkbakBase64,'base64');
      if(bytes.length>128*1024*1024)throw bad('Backup too large');
      if(encryptedBackup(bytes)){
        try{bytes=await openBackup(bytes,body.password,volumeKey(db.db).backupKey());}
        catch{throw new HttpError(400,'BACKUP_DECRYPT_FAILED','Invalid backup or password','validation');}
      }
      return {body:{requestKey:body.requestKey},normalized:normalizeIncomingBackup(bytes,db.db)};
    }
    if(Buffer.byteLength(JSON.stringify(body))>128*1024*1024)throw bad('Backup too large');
    return {body,normalized:normalizeIncomingBackup(body.backup,db.db)};
  };
  router.post('/backup/import/preview',{bodyLimit:Math.ceil(128*1024*1024/3)*4+4096},async(request)=>{if(!Buffer.isBuffer(request.body)){const body=bodyObject(request.body);if(Object.keys(body).some(key=>!['backup','parkbakBase64','password'].includes(key)))throw bad('Unexpected preview field');}const {normalized}=await unpackIncomingBackup(request);await preparePrivateBackup(db.db,normalized,validatePrivateState);const encrypted=await connectionSecrets(normalized);return {...previewBackupImport(db.db,normalized,encrypted),requestId:request.id};});
  router.post('/backup/import',{bodyLimit:Math.ceil(128*1024*1024/3)*4+4096},async(request,reply)=>{const {body,normalized}=await unpackIncomingBackup(request);await preparePrivateBackup(db.db,normalized,validatePrivateState);const encrypted=await connectionSecrets(normalized);return idempotent(db,request,reply,'backup.import',body,normalized,()=>{const result=importBackup(db.db,normalized,encrypted);invalidateHome();appendEvent(db,'account.updated','account','app',{restored:true});return {...result,requestId:request.id};});});
}
