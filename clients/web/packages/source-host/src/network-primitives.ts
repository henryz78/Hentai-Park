import net from 'node:net';

export class HostError extends Error {
  readonly code: string;
  readonly details?: Record<string, unknown>;
  readonly status?: number;
  constructor(code: string, message: string, details?: Record<string, unknown>) {
    super(message);
    this.name = 'HostError';
    this.code = code;
    this.details = details;
    if (typeof details?.status === 'number') this.status = details.status;
  }
}

export interface NetworkRequest {
  url: string;
  method?: string;
  headers?: Record<string, string>;
  body?: string;
  bodyBase64?: string;
  responseType?: 'text' | 'base64';
  followRedirects?: boolean;
  mode?: 'auto' | 'browser' | 'native';
  origin?: string;
  readOnly?: boolean;
  connectAddress?: string;
  timeout?: number;
  invocation?: string;
  // 由宿主按调用编号绑定的业务截止时间（Unix 毫秒），不接受插件自行指定。
  searchDeadlineAt?: number;
  challengeDeadlineAt?: number;
  reportStage?: (stage: 'challenge' | 'confirmation' | 'resuming') => void;
  signal?: AbortSignal;
}

export interface NetworkResponse {
  status: number;
  headers: Record<string, string>;
  body: string;
  url: string;
}

function ipv6Bits(input: string): bigint {
  let value = input.toLowerCase();
  if (value.includes('.')) {
    const at = value.lastIndexOf(':');
    const p = value.slice(at + 1).split('.').map(Number);
    value =
      value.slice(0, at + 1) +
      (p[0]! * 256 + p[1]!).toString(16) +
      ':' +
      (p[2]! * 256 + p[3]!).toString(16);
  }
  const halves = value.split('::');
  const left = halves[0] ? halves[0].split(':') : [];
  const right = halves[1] ? halves[1].split(':') : [];
  const parts =
    halves.length === 1 ? left : [...left, ...Array(8 - left.length - right.length).fill('0'), ...right];
  return parts.reduce((bits, part) => (bits << 16n) | BigInt(parseInt(part, 16)), 0n);
}

const BENCHMARK_IPV6_PREFIX = ipv6Bits('2001:2::');
const prefixContains = (value: bigint, prefix: bigint, length: number) =>
  value >> BigInt(128 - length) === prefix >> BigInt(128 - length);

let allowFakeIpRanges = false;
/**
 * Clash / Mihomo / sing-box / Surge map domains
 * into RFC 2544 (198.18.0.0/15) and RFC 5180 (2001:2::/48) in TUN fake-ip mode while TLS still
 * verifies the original hostname and certificate chain.
 */
export function configureFakeIpAllowed(allowed: boolean) {
  allowFakeIpRanges = allowed;
}

export function isFakeIpAllowed(): boolean {
  return allowFakeIpRanges;
}

export function isPrivateAddress(address: string, permitFakeIp = allowFakeIpRanges): boolean {
  const v = address.toLowerCase().replace(/^\[|\]$/g, '');
  const family = net.isIP(v);
  if (family === 4) {
    const [a, b, c, d] = v.split('.').map(Number) as [number, number, number, number];
    if (permitFakeIp && a === 198 && (b === 18 || b === 19)) return false;
    return (
      a === 0 ||
      a === 10 ||
      a === 127 ||
      (a === 100 && b >= 64 && b <= 127) ||
      (a === 169 && b === 254) ||
      (a === 172 && b >= 16 && b <= 31) ||
      (a === 192 && (b === 168 || (b === 0 && c === 0 && d !== 9 && d !== 10) || (b === 0 && c === 2) || (b === 88 && c === 99))) ||
      (a === 198 && (b === 18 || b === 19 || (b === 51 && c === 100))) ||
      (a === 203 && b === 0 && c === 113) ||
      a >= 224
    );
  }
  if (family !== 6 || v.includes('%')) return true;
  const bits = ipv6Bits(v);
  const embedded = () => {
    const value = Number(bits & 0xffffffffn);
    return isPrivateAddress(
      [(value >>> 24) & 255, (value >>> 16) & 255, (value >>> 8) & 255, value & 255].join('.'),
      permitFakeIp,
    );
  };
  if (bits >> 32n === 0xffffn || bits >> 32n === 0x64ff9b0000000000000000n) return embedded();
  if (permitFakeIp && prefixContains(bits, BENCHMARK_IPV6_PREFIX, 48)) return false;
  if (
    v === '::' ||
    v === '::1' ||
    /^f[cd]/.test(v) ||
    /^fe[89ab]/.test(v) ||
    v.startsWith('2001:db8:') ||
    v.startsWith('3fff:')
  ) {
    return true;
  }
  return false;
}
