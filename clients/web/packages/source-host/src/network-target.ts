import { lookupSite } from './doh.js';
import dns from 'node:dns/promises';
import net from 'node:net';
import { HostError, isPrivateAddress } from './network-primitives.js';
import { hasHttpProxy } from './proxy.js';
import { hostAllowed } from './transport-policy.js';

export async function validateNetworkUrl(
  raw: string,
  domains: string[] | undefined,
  lookup: typeof dns.lookup = dns.lookup,
  allowPort = false,
  connectAddress?: string,
) {
  let target: URL;
  try {
    target = new URL(raw);
  } catch {
    throw new HostError('BLOCKED', 'invalid URL');
  }
  if (
    target.protocol !== 'https:' ||
    target.username ||
    target.password ||
    target.hostname === 'localhost' ||
    target.hostname.endsWith('.local') ||
    (!allowPort && Boolean(target.port)) ||
    (domains !== undefined && !hostAllowed(target.hostname, domains))
  ) {
    throw new HostError('BLOCKED', 'network target is outside declared domains');
  }

  // Explicit direct route IP (e.g., pica.js route probing): validate public IP while preserving original target hostname for TLS SNI
  if (connectAddress !== undefined) {
    const ipFamily = net.isIP(connectAddress);
    if (!ipFamily || isPrivateAddress(connectAddress, false)) {
      throw new HostError('BLOCKED', 'connectAddress must be a public IP literal');
    }
    return { target, addresses: [{ address: connectAddress, family: ipFamily }] };
  }

  // When an instance HTTP/HTTPS CONNECT proxy is configured and default lookup is used,
  // avoid poisoned local DNS resolution and let the proxy resolve the public hostname remotely.
  const ipLiteralFamily = net.isIP(target.hostname.replace(/^\[|\]$/g, ''));
  if (ipLiteralFamily) {
    if (isPrivateAddress(target.hostname)) throw new HostError('BLOCKED', 'private address is blocked');
    return { target, addresses: [{ address: target.hostname.replace(/^\[|\]$/g, ''), family: ipLiteralFamily }] };
  }
  if (hasHttpProxy() && lookup === dns.lookup) {
    return { target, addresses: [{ address: 'proxy-remote', family: 4 }] };
  }

  let addresses;
  try {
    addresses = await lookupSite(target.hostname, lookup);
  } catch {
    throw new HostError('NETWORK', 'host resolution failed', {
      reason: 'DNS',
      transport: 'native',
      host: target.hostname,
    });
  }
  if (!addresses.length || addresses.some((a) => isPrivateAddress(a.address))) {
    throw new HostError('BLOCKED', 'private address is blocked', {
      reason: 'PRIVATE_ADDRESS',
      transport: 'native',
      host: target.hostname,
    });
  }
  return { target, addresses };
}
