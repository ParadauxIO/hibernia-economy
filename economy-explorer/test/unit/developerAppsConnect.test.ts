import { beforeEach, describe, expect, it, vi } from 'vitest';
import { NextRequest, type NextFetchEvent } from 'next/server';

const { identity, limit } = vi.hoisted(() => ({ identity: vi.fn(), limit: vi.fn() }));
vi.mock('@/lib/requestRateLimit', () => ({ checkAccountRateLimit: limit }));
vi.mock('@/lib/auth/authjs', () => ({ auth: (handler: unknown) => handler }));
vi.mock('@/lib/sql/identity', () => ({ findIdentityBySub: identity }));
import proxy from '@/proxy';
import config from '@/next.config';
import { returnLocation } from '@/lib/developerApps/returnTo';
import { amount, versionSchema } from '@/lib/developerApps/input';

const APP = '11111111-1111-4111-8111-111111111111';
const TOKEN = 'link-token-abcdef123456';
const request = (path: string) => Object.assign(new NextRequest(`http://localhost${path}`), { auth: null });
const event = {} as NextFetchEvent;
const log = vi.spyOn(console, 'log').mockImplementation(() => {});

beforeEach(() => { vi.clearAllMocks(); limit.mockResolvedValue(null); });

describe('customer link tokens', () => {
  it('leaves the address for an HttpOnly cookie before anything records it', async () => {
    const res = (await proxy(request(`/connect/${APP}?link=${TOKEN}&extra=1`), event))!;
    expect(res.status).toBe(307);
    expect(res.headers.get('location')).toBe(`http://localhost/connect/${APP}?customer=1`);
    expect(res.headers.get('referrer-policy')).toBe('no-referrer');
    const cookie = res.headers.get('set-cookie')!;
    expect(cookie).toContain(`app_link_${APP}=${TOKEN}`);
    expect(cookie).toMatch(/HttpOnly/i);
    expect(cookie).toMatch(/SameSite=lax/i);
    expect(cookie).toContain('Path=/connect');
    expect(JSON.stringify(log.mock.calls)).not.toContain(TOKEN);
    expect(identity).not.toHaveBeenCalled();
  });

  it('keeps the way back through sign-in, without the token', async () => {
    const res = (await proxy(request(`/connect/${APP}?customer=1`), event))!;
    const location = new URL(res.headers.get('location')!);
    expect(location.pathname).toBe('/access');
    expect(location.searchParams.get('callbackUrl')).toBe(`/connect/${APP}?customer=1`);
  });

  it('drops a value that is not a token, and clears an older one', async () => {
    const res = (await proxy(request(`/connect/${APP}?link=${encodeURIComponent('a b;c')}`), event))!;
    expect(res.headers.get('location')).toBe(`http://localhost/connect/${APP}?customer=1`);
    expect(res.headers.get('set-cookie')).toMatch(/app_link_[^=]+=;.*Max-Age=0/i);
  });

  it('forbids framing and cross-site referrers on the approval page', async () => {
    const rules = await config.headers!();
    const value = (source: string, key: string) => rules.find((r) => r.source === source)?.headers.find((h) => h.key === key)?.value;
    expect(value('/connect/:path*', 'Referrer-Policy')).toBe('same-origin');
    expect(value('/:path*', 'X-Frame-Options')).toBe('DENY');
    expect(value('/:path*', 'Content-Security-Policy')).toBe("frame-ancestors 'none'");
  });
});

describe('where a decision goes', () => {
  it('is the returned address with the status and grant', () => {
    expect(returnLocation('https://a.example/cb?k=1&grant_id=old', 'declined')).toBe('https://a.example/cb?k=1&status=declined');
    expect(returnLocation('https://a.example/cb', 'approved', APP)).toBe(`https://a.example/cb?status=approved&grant_id=${APP}`);
  });
  it('is nowhere for anything that is not a web address', () => {
    for (const bad of ['javascript:alert(1)', 'data:text/html,x', '/relative', '', null, undefined, 5]) {
      expect(returnLocation(bad, 'approved')).toBeNull();
    }
  });
});

describe('posted values', () => {
  it('takes only positive amounts with two decimals', () => {
    expect(amount(' 10.50 ')).toBe('10.50');
    for (const bad of ['0', '0.00', '-1', '1.001', '1e3', '1,000', '', 5, null]) expect(amount(bad)).toBeNull();
  });
  it('checks an app’s fields', () => {
    const good = { name: 'n', description: 'd', permissions: ['payments.create', 'balance.read'], permissionReason: 'r',
      returnUrl: '', supportContact: 's', discordHandle: 'h', backupContact: 'b', hostingProvider: 'p' };
    expect(versionSchema.parse(good)).toMatchObject({ permissions: ['balance.read', 'payments.create'], returnUrl: null, sourceUrl: null });
    for (const bad of [{ permissions: [] }, { permissions: ['admin'] }, { returnUrl: 'javascript:alert(1)' },
      { name: ' ' }, { returnUrl: 'https://user:pw@a.example/' },
      { returnUrl: 'http://a.example/' }, { websiteUrl: 'http://a.example/' }, { discordUrl: 'http://a.example/' },
      { sourceUrl: 'http://a.example/' }]) {
      expect(versionSchema.safeParse({ ...good, ...bad }).success).toBe(false);
    }
  });
});
