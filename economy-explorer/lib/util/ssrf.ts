import 'server-only';
import { lookup } from 'node:dns/promises';
import net from 'node:net';

/**
 * Webhook URL guard for player-supplied webhook URLs. Requires https on the
 * default port, an explicit host, no credentials, and that every resolved
 * address is a public unicast address.
 *
 * The REST API's `SsrfValidator` (treasury-rest-api, package
 * io.paradaux.treasuryrestapi.util) blocks the same address set; keep the two
 * lists identical. This check is the early reject that gives the user a clear
 * message. The enforcement point is the REST API, which validates at
 * registration and again before every delivery.
 *
 * Blocked IPv4: 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8,
 * 169.254.0.0/16, 172.16.0.0/12, 192.0.0.0/24, 192.0.2.0/24, 192.168.0.0/16,
 * 198.18.0.0/15, 198.51.100.0/24, 203.0.113.0/24 and 224.0.0.0/3 (multicast,
 * reserved and broadcast).
 *
 * IPv6 is parsed into 16 bytes. Blocked: ::/96 and ::ffff:0:0/96 (the embedded
 * IPv4 address is checked against the IPv4 list), 64:ff9b::/96 (embedded IPv4
 * checked), 2002::/16 (embedded IPv4 checked), 64:ff9b:1::/48, 2001::/32,
 * 2001:db8::/32, fc00::/7, fe80::/10, fec0::/10 and ff00::/8.
 */
export async function assertPublicHttpsUrl(raw: string): Promise<URL> {
  let u: URL;
  try {
    u = new URL(raw.trim());
  } catch {
    throw new Error('Webhook URL is not a valid URL.');
  }
  if (u.protocol !== 'https:') throw new Error('Webhook URL must use https.');
  if (!u.hostname) throw new Error('Webhook URL must include a host.');
  if (u.username || u.password) throw new Error('Webhook URL must not contain credentials.');
  // URL drops an explicit :443 for https, so any remaining port is non-default.
  if (u.port !== '') throw new Error('Webhook URL must use the default https port (443).');

  const host = u.hostname.replace(/^\[/, '').replace(/\]$/, ''); // strip IPv6 brackets
  let addrs: string[];
  if (net.isIP(host)) {
    addrs = [host];
  } else {
    try {
      addrs = (await lookup(host, { all: true })).map((r) => r.address);
    } catch {
      throw new Error('Webhook URL host could not be resolved.');
    }
  }
  if (addrs.length === 0) throw new Error('Webhook URL host could not be resolved.');
  for (const a of addrs) {
    if (isBlockedAddress(a)) throw new Error('Webhook URL must resolve to a public address.');
  }
  return u;
}

/** True for anything other than a routable public unicast address. */
export function isBlockedAddress(ip: string): boolean {
  const v = net.isIP(ip);
  if (v === 4) return isBlockedV4(ip.split('.').map(Number));
  if (v === 6) {
    const bytes = parseIPv6(ip);
    return bytes === null || isBlockedV6(bytes);
  }
  return true;
}

function isBlockedV4(o: number[]): boolean {
  const [a, b, c] = o;
  if (o.length !== 4 || a === undefined || b === undefined || c === undefined) return true;
  if (o.some((n) => !Number.isInteger(n) || n < 0 || n > 255)) return true;
  if (a === 0) return true; // 0.0.0.0/8
  if (a === 10) return true; // 10.0.0.0/8
  if (a === 100 && b >= 64 && b <= 127) return true; // 100.64.0.0/10
  if (a === 127) return true; // 127.0.0.0/8
  if (a === 169 && b === 254) return true; // 169.254.0.0/16
  if (a === 172 && b >= 16 && b <= 31) return true; // 172.16.0.0/12
  if (a === 192 && b === 0 && c === 0) return true; // 192.0.0.0/24
  if (a === 192 && b === 0 && c === 2) return true; // 192.0.2.0/24
  if (a === 192 && b === 168) return true; // 192.168.0.0/16
  if (a === 198 && (b === 18 || b === 19)) return true; // 198.18.0.0/15
  if (a === 198 && b === 51 && c === 100) return true; // 198.51.100.0/24
  if (a === 203 && b === 0 && c === 113) return true; // 203.0.113.0/24
  if (a >= 224) return true; // 224.0.0.0/3
  return false;
}

/** Parses an IPv6 literal (without brackets) into 16 bytes, or null when malformed. */
function parseIPv6(input: string): number[] | null {
  let s = input.toLowerCase();
  const zone = s.indexOf('%');
  if (zone >= 0) s = s.slice(0, zone);
  let tail: number[] = [];
  if (s.includes('.')) {
    const colon = s.lastIndexOf(':');
    const quad = s
      .slice(colon + 1)
      .split('.')
      .map(Number);
    if (quad.length !== 4 || quad.some((n) => !Number.isInteger(n) || n < 0 || n > 255)) return null;
    tail = [(quad[0]! << 8) | quad[1]!, (quad[2]! << 8) | quad[3]!];
    s = s.slice(0, colon + 1) + '0:0';
  }
  const halves = s.split('::');
  if (halves.length > 2) return null;
  const parse = (part: string): number[] | null => {
    if (part === '') return [];
    const out: number[] = [];
    for (const g of part.split(':')) {
      if (!/^[0-9a-f]{1,4}$/.test(g)) return null;
      out.push(parseInt(g, 16));
    }
    return out;
  };
  const head = parse(halves[0]!);
  const back = halves.length === 2 ? parse(halves[1]!) : [];
  if (head === null || back === null) return null;
  let groups: number[];
  if (halves.length === 2) {
    const fill = 8 - head.length - back.length;
    if (fill < 1) return null;
    groups = [...head, ...new Array<number>(fill).fill(0), ...back];
  } else {
    groups = head;
  }
  if (groups.length !== 8) return null;
  if (tail.length === 2) {
    groups[6] = tail[0]!;
    groups[7] = tail[1]!;
  }
  return groups.flatMap((g) => [g >> 8, g & 0xff]);
}

function isBlockedV6(b: number[]): boolean {
  const g = (i: number) => (b[2 * i]! << 8) | b[2 * i + 1]!;
  const zeroGroups = (n: number) => b.slice(0, 2 * n).every((x) => x === 0);
  const v4 = (at: number) => isBlockedV4(b.slice(at, at + 4));
  if (zeroGroups(5) && (g(5) === 0 || g(5) === 0xffff)) return v4(12); // ::/96, ::ffff:0:0/96
  if (g(0) === 0x64 && g(1) === 0xff9b) {
    if (g(2) === 0 && g(3) === 0 && g(4) === 0 && g(5) === 0) return v4(12); // 64:ff9b::/96
    if (g(2) === 1) return true; // 64:ff9b:1::/48
  }
  if (g(0) === 0x2002) return v4(2); // 2002::/16, embedded IPv4 follows the prefix
  if (g(0) === 0x2001 && g(1) === 0) return true; // 2001::/32
  if (g(0) === 0x2001 && g(1) === 0x0db8) return true; // 2001:db8::/32
  if ((b[0]! & 0xfe) === 0xfc) return true; // fc00::/7
  if (b[0] === 0xfe && (b[1]! & 0x80) !== 0) return true; // fe80::/10 and fec0::/10
  if (b[0] === 0xff) return true; // ff00::/8
  return false;
}
