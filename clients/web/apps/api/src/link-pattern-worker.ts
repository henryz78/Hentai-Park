import { parentPort, workerData } from 'node:worker_threads';
import type { PluginManifest } from '@hentai-park/source-contract';

export type LinkPatterns = Pick<PluginManifest, 'linkPatterns' | 'idPattern'>;
const { input, patterns }: { input: string; patterns: LinkPatterns[] } = workerData;

function matchIds({ linkPatterns, idPattern }: LinkPatterns): string[] {
  const ids: string[] = [];
  for (const pattern of linkPatterns ?? []) {
    for (const match of input.matchAll(new RegExp(pattern, 'g'))) {
      if (ids.length >= 100) throw new Error('match limit');
      const id = match[1] ?? match[0];
      if (id) ids.push(id);
    }
  }
  if (!ids.length && idPattern) {
    const text = input.trim();
    const match = new RegExp(idPattern).exec(text);
    if (match && match[0] === text) {
      ids.push(match[2] ? String(match[1]) + '/' + match[2] : match[1] ?? match[0]);
    }
  }
  return [...new Set(ids)];
}

parentPort!.postMessage(patterns.map(matchIds));
