import dns from 'node:dns/promises';
import https from 'node:https';
import net from 'node:net';
import packet from 'dns-packet';
import { isPrivateAddress } from './network-primitives.js';

type Address = { address: string; family: number };
type Kind = 'A' | 'AAAA';
const bad = () => new Error('DNS resolution failed');
const name = (value: string) => value.toLowerCase().replace(/\.$/, '');

function allowed(address:string) {
  if (isPrivateAddress(address, false)) return false;
  // Reject non-global IPv6 including IPv4-compatible addresses and TUN ranges.
  if (net.isIP(address) !== 6) return true;
  const v = new URL('https://[' + address + ']/').hostname.slice(1,-1);
  return /^[23]/.test(v) && !/^(?:2001:(?:[0-9a-f]{1,2}|1[0-9a-f]{2}|db8):|2002:|3fff:)/i.test(v);
}

export function parseDnsResponse(data: Buffer, host: string, type: Kind): Address[] {
  if (data.length > 16384 || data.length < 12 || (data.readUInt16BE(2) & 0xfa0f) !== 0x8000) throw bad();
  const response = packet.decode(data);
  const q = response.questions?.[0];
  if (response.id !== 0 || response.questions?.length !== 1 || !q || q.class !== 'IN' ||
      name(q.name) !== name(host) || q.type !== type) throw bad();
  const answers = (response.answers ?? []).filter(row => row.type !== 'OPT');
  let owner = name(host);
  for (let i = 0; i < 8; i++) {
    const alias = answers.find(row => row.class === 'IN' && row.type === 'CNAME' && name(row.name) === owner);
    if (!alias || typeof alias.data !== 'string') break;
    owner = name(alias.data);
  }
  const addresses = new Set<string>();
  const family = type === 'A' ? 4 : 6;
  for (const row of answers) {
    if (row.class === 'IN' && row.type === type && name(row.name) === owner &&
        typeof row.data === 'string' && net.isIP(row.data) === family && allowed(row.data)) addresses.add(row.data);
  }
  return [...addresses].slice(0, 8).map(address => ({address, family}));
}

async function query(url: URL, host: string, type: Kind, bootstrap: Address[], signal: AbortSignal) {
  const body = packet.encode({type:'query', id:0, flags:packet.RECURSION_DESIRED, questions:[{name:host, type, class:'IN'}]});
  return new Promise<Address[]>((resolve, reject) => {
    const req = https.request(url, {
      signal, method:'POST', agent:false,
      headers:{Accept:'application/dns-message','Content-Type':'application/dns-message','Content-Length':body.length},
      lookup: (_host, options, done) => done(null, options.all ? bootstrap : bootstrap[0]!.address, bootstrap[0]!.family),
    }, res => {
      res.on('error', reject);
      if (res.statusCode !== 200 || res.headers['content-type']?.split(';')[0]?.trim().toLowerCase() !== 'application/dns-message') {
        res.destroy();
        reject(bad());
        return;
      }
      const chunks: Buffer[] = [];
      let total = 0;
      res.on('data', (chunk:Buffer) => {
        total += chunk.length;
        if (total > 16384) res.destroy(bad());
        else chunks.push(chunk);
      });
      res.on('end', () => {
        try { resolve(parseDnsResponse(Buffer.concat(chunks), host, type)); }
        catch { reject(bad()); }
      });
    });
    req.on('error', reject);
    req.end(body);
  });
}

let resolver = '';
export function configureDoh(url: string) { resolver = url; }

export function validateDoh(raw: string) {
  if (!/^https:\/\/[^/]/i.test(raw) || raw.length > 1024 || /[@\\?#\s]/.test(raw)) throw bad();
  const url = new URL(raw);
  if (url.protocol !== 'https:' || url.port === '0') throw bad();
  const server = url.hostname.replace(/^\[|\]$/g,'');
  if (net.isIP(server) ? !allowed(server) :
      !server.includes('.') || /(?:^|\.)(localhost|internal|local|home\.arpa|onion)\.?$/i.test(server)) throw bad();
  return {url, server};
}

// Explicit proxy, pinned addresses and test lookups keep their own routes.
export async function lookupSite(host:string, lookup:typeof dns.lookup = dns.lookup): Promise<Address[]> {
  const raw = resolver;
  if (!raw || lookup !== dns.lookup || net.isIP(host.replace(/^\[|\]$/g,''))) return lookup(host,{all:true});
  if (!host.includes('.') || /(?:^|\.)(localhost|internal|local|home\.arpa|onion)\.?$/i.test(host)) throw bad();
  const {url, server} = validateDoh(raw);
  const signal = AbortSignal.timeout(5000);
  const resolve = async () => {
    const bootstrap = (await dns.lookup(server,{all:true})).filter(a => allowed(a.address));
    if (!bootstrap.length) throw bad();
    const results = await Promise.allSettled([query(url,host,'A',bootstrap,signal),query(url,host,'AAAA',bootstrap,signal)]);
    const addresses = results.flatMap(r => r.status === 'fulfilled' ? r.value : []);
    if (!addresses.length) throw bad();
    return addresses;
  };
  return Promise.race([resolve(), new Promise<never>((_,reject) =>
    signal.addEventListener('abort', () => reject(bad()), {once:true}))]);
}
