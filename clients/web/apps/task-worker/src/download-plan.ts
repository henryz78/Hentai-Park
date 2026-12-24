import type { DatabaseSync } from 'node:sqlite';
import { hlsEntries } from './hls.js';
import { classifySourceError, permanent, runtimeText } from './task-errors.js';
import type { DownloadContext, DownloadEntry, ContentId, SourceHostInvoker } from './download-types.js';

export async function downloadPlan(
    db: DatabaseSync, host: SourceHostInvoker, params: ContentId, context: DownloadContext,
    variant: string, lineKey?: string,
): Promise<{entries: DownloadEntry[]; release?: () => Promise<void>}> {
    const {source, workId, chapterId} = params;
    const options = {signal: context.signal};
    let entries: DownloadEntry[];
    let release: (() => Promise<void>) | undefined;
    try {
        const work=db.prepare('SELECT media_kind,metadata_json FROM works WHERE source=? AND work_id=?').get(source,workId);
        const node=db.prepare('SELECT node_type,node_metadata_json FROM chapters WHERE source=? AND work_id=? AND chapter_id=?').get(source,workId,chapterId);
        const kind=String(work?.media_kind??host.manifest!.type);
        const post = work && JSON.parse(String(work.metadata_json ?? '{}')).presentation === 'post';
        const metadata = node && JSON.parse(String(node.node_metadata_json ?? '{}'));
        if (lineKey || kind === 'article' || kind === 'mixed' || post ||
            typeof metadata?.postMediaId === 'string' || metadata?.postText === true) {
            if (!host.downloadPlan) throw permanent('UNSUPPORTED');
            const plan = await host.downloadPlan(workId, chapterId, {...options, variant, lineKey});
            release = async () => { await plan.release?.(); };
            if (!Array.isArray(plan.entries) || !plan.entries.length || plan.entries.length > 20000)
                throw permanent('SOURCE_PROTOCOL_ERROR');
            entries = [];
            for (const entry of plan.entries) {
                if (entry.format === 'hls') {
                    const group = await hlsEntries(host, runtimeText(entry.url, 'url', 16384), context,
                        undefined, entry.mediaContext, entry.hls, false, entries.length);
                    for (const file of group) {
                        entries.push(file.kind === 'manifest'
                            ? {...file, blockIndex: entry.blockIndex, previewOnly: entry.previewOnly}
                            : file);
                    }
                } else {
                    if (!['image','video','audio','data','script','subtitle'].includes(entry.kind) ||
                        !entry.url && !entry.attachment && !entry.data) throw permanent('SOURCE_PROTOCOL_ERROR');
                    const kind = entry.kind === 'data'
                        ? ['txt','text'].includes(entry.format ?? '') ? 'script' : 'attachment'
                        : entry.kind;
                    entries.push({...entry, kind, url: entry.url ?? ''});
                }
                if (entries.length > 20000) throw permanent('HLS_LIMIT');
            }
        }
        else if(kind==='novel'){
            const body=await host.invoke('textChapter',params,options) as Record<string,unknown>;
            if(!body||!Array.isArray(body.paragraphs)||!body.paragraphs.length||body.paragraphs.some(p=>typeof p!=='string'||!p||/[\u0000-\u0008\u000b\u000c\u000e-\u001f]/.test(p))||JSON.stringify(body.paragraphs).length>2_000_000)throw permanent('SOURCE_PROTOCOL_ERROR');
            entries=[{url:'',identity:chapterId,kind:'novel',format:'json',data:Buffer.from(JSON.stringify({title:typeof body.title==='string'?body.title:'',paragraphs:body.paragraphs}))}];
        }
        else if(node?.node_type&&['subtitle','script','image','other'].includes(String(node.node_type))){
            const resource=await host.invoke('voiceResource',{...params,nodeId:chapterId},options) as Record<string,unknown>;
            entries=[{url:runtimeText(resource.url,'url',16384),identity:chapterId,kind:node.node_type==='image'?'image':node.node_type==='subtitle'?'subtitle':node.node_type==='other'?'attachment':'script',format:typeof resource.format==='string'?resource.format:undefined}];
        }
        else if (kind === 'comic') {
            const raw = await host.invoke('chapter', params, options) as Record<string, unknown>;
            if (!raw || !Array.isArray(raw.pages) || !raw.pages.length || raw.pages.length > 20000)
                throw permanent('SOURCE_PROTOCOL_ERROR');
            entries = [];
            for (let index = 0; index < raw.pages.length; index++) {
                context.assertLease();
                let page:Record<string,unknown> = typeof raw.pages[index]==='string'?{url:raw.pages[index]}:raw.pages[index] as Record<string, unknown>;
                if (!page || typeof page !== 'object')
                    throw permanent('SOURCE_PROTOCOL_ERROR');
                if (!page.url && page.token !== undefined)
                    page = await host.invoke('resolveImage', { ...params, index, token: page.token, retry: 0 }, options) as Record<string, unknown>;
                entries.push({ url: runtimeText(page.url, 'url', 16384),identity:typeof page.id==='string'?runtimeText(page.id,'page.id'):undefined, kind: 'image',transform:page.transform,mediaContext:host.mediaContext?.(page) });
            }
        }
        else if (kind === 'video' || kind === 'voice'||node?.node_type==='audio'||node?.node_type==='video') {
            const raw = await host.invoke('videos', params, options);
            if (!Array.isArray(raw) || !raw.length)
                throw permanent('SOURCE_PROTOCOL_ERROR');
            const candidates = raw.filter((item): item is Record<string, unknown> => !!item && typeof item === 'object');
            const selected = variant === 'original' || variant === 'stream' ? candidates.find(item => item.preferred === true) ?? candidates[0] : candidates.find(item => String(item.quality) === variant || item.label === variant);
            if (!selected)
                throw permanent('UNSUPPORTED_VARIANT');
            const url = runtimeText(selected.url, 'url', 16384);
            const mediaContext=host.mediaContext?.(selected);
            entries = selected.format === 'hls' ? await hlsEntries(host, url, context, typeof selected.quality === 'number' ? selected.quality : undefined,mediaContext,selected.hls as {manifest:string;keys:Record<string,string>}|undefined) : [{ url,identity:chapterId, kind:node?.node_type==='audio'||kind==='voice'?'audio':'video',format:typeof selected.format==='string'?selected.format:undefined,mediaContext }];
        }
        else
            throw permanent('UNSUPPORTED');
        return {entries, release};
    } catch (error) {
        await release?.();
        throw classifySourceError(error);
    }
}
