import { readFileSync } from 'node:fs';
import { writeFile } from 'node:fs/promises';
import { fetchPinnedResource } from '@hentai-park/source-host';
import { compareVersions } from '@hentai-park/source-contract';

export const webVersion: string = JSON.parse(readFileSync(new URL('../../../package.json', import.meta.url), 'utf8')).version;
const endpoint = 'https://api.github.com/repos/twobirdsfly/Hentai-Park/releases/latest';
const releases = 'https://github.com/twobirdsfly/Hentai-Park/releases/tag/';
const invalid = () => Object.assign(new Error('Update unavailable'), { statusCode: 502, code: 'NETWORK' });

export function parseRelease(value: Record<string, unknown>) {
  const tag = value.tag_name;
  if (typeof tag !== 'string' || !/^v(?:0|[1-9]\d{0,7})(?:\.(?:0|[1-9]\d{0,7})){2}$/.test(tag) ||
      value.draft !== false || value.prerelease !== false || value.html_url !== releases + tag) throw invalid();
  const latest = tag.slice(1);
  return { current: webVersion, latest, url: releases + tag, notes: typeof value.body === 'string' ? value.body.slice(0, 65536) : '',
    available: compareVersions(latest, webVersion) > 0 || compareVersions(latest, webVersion) === 0 && webVersion.includes('-'),
    managed: process.env.WEB_UPDATE_AGENT === '1' };
}

async function fetchRelease() {
  const response = await fetchPinnedResource(endpoint, ['api.github.com'], {
    headers: { Accept: 'application/vnd.github+json', 'Accept-Encoding': 'identity' },
    followRedirects: false, signal: AbortSignal.timeout(15000),
  });
  if (!response.ok || !response.body) { await response.body?.cancel(); throw invalid(); }
  const reader = response.body.getReader();
  const chunks: Uint8Array[] = [];
  let size = 0;
  try {
    for (;;) {
      const next = await reader.read();
      if (next.done) break;
      size += next.value.length;
      if (size > 8 * 1024 * 1024) throw invalid();
      chunks.push(next.value);
    }
  } finally { await reader.cancel().catch(() => {}); }
  return parseRelease(JSON.parse(Buffer.concat(chunks).toString('utf8')));
}

export function softwareUpdates() {
  let cached: ReturnType<typeof fetchRelease> | undefined;
  let checkedAt = 0;
  function check(manual: boolean) {
    if (!cached || Date.now() - checkedAt >= (manual ? 60000 : 12 * 3600000)) {
      checkedAt = Date.now();
      cached = fetchRelease().catch(() => { cached = undefined; throw invalid(); });
    }
    return cached;
  }
  async function schedule(body: unknown) {
    if (process.env.WEB_UPDATE_AGENT !== '1') throw Object.assign(new Error('Disabled'), { statusCode: 403 });
    const result = await check(true);
    if (!result.available || result.latest !== (body as {version?:unknown})?.version)
      throw Object.assign(new Error('Version changed'), { statusCode: 409 });
    // The host reads a single fixed version marker. It never accepts image names, paths or commands.
    await writeFile('/tmp/hp-update-' + result.latest, '', {flag:'wx', mode:0o600}).catch(error => {
      if (error.code !== 'EEXIST') throw error;
    });
    return { accepted: true };
  }
  return { check, schedule };
}
