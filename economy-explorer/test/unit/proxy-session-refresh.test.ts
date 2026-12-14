import { describe, expect, it, vi } from 'vitest';
import { NextRequest, NextResponse, type NextFetchEvent } from 'next/server';

// Auth.js's middleware wrapper re-issues the session cookie on every response it
// handles. Model exactly that: run the handler as a signed-in, linked viewer, then
// append a refreshed session cookie, as next-auth/lib/index.js does.
vi.mock('@/lib/auth/authjs', () => ({
  auth:
    (handler: (req: NextRequest, event: NextFetchEvent) => Promise<Response>) =>
    async (req: NextRequest, event: NextFetchEvent) => {
      Object.assign(req, {
        auth: { keycloakSub: 'sub-alice', minecraftUuid: '00000000-0000-0000-0000-00000000a1ce', minecraftName: 'Alice' },
      });
      const res = await handler(req, event);
      res.headers.append('set-cookie', 'authjs.session-token=refreshed; Path=/; HttpOnly; SameSite=Lax');
      return res;
    },
}));
vi.mock('@/lib/requestRateLimit', () => ({ checkAccountRateLimit: async () => null }));
vi.mock('@/lib/sql/identity', () => ({
  findIdentityBySub: async () => ({ playerUuid: '00000000-0000-0000-0000-00000000a1ce' }),
  upsertIdentity: vi.fn(),
}));

import proxy, { extendsSession, withoutSessionRefresh } from '@/proxy';

const event = { waitUntil: () => undefined } as unknown as NextFetchEvent;
const BROWSER = 'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Safari/537.36';

function request(path: string, headers: Record<string, string> = {}) {
  return new NextRequest(`http://127.0.0.1:3000${path}`, {
    headers: { 'user-agent': BROWSER, cookie: 'authjs.session-token=current', ...headers },
  });
}

const sessionCookies = (res: Response | null | undefined | void) =>
  (res ? res.headers.getSetCookie() : []).filter((c) => c.startsWith('authjs.session-token='));

// What a browser sends. Next strips its own router headers (rsc, next-router-prefetch)
// before the proxy runs, so the proxy only ever sees the browser's Sec-Fetch-* ones.
const DOCUMENT = { 'sec-fetch-dest': 'document', 'sec-fetch-mode': 'navigate' };
const FETCH = { 'sec-fetch-dest': 'empty', 'sec-fetch-mode': 'cors' };

describe('session refresh on protected requests (PAR-599)', () => {
  it('a document navigation to a protected page extends the session', async () => {
    const res = await proxy(request('/me', DOCUMENT), event);
    expect(sessionCookies(res)).toEqual(['authjs.session-token=refreshed; Path=/; HttpOnly; SameSite=Lax']);
  });

  it.each([
    ['an RSC prefetch (router headers already stripped by Next)', FETCH],
    ['a client-side navigation', FETCH],
    ['a server action', { ...FETCH, 'next-action': 'abc' }],
    ['a speculative prerender', { ...DOCUMENT, 'sec-purpose': 'prefetch;prerender' }],
    ['a request with no Sec-Fetch-Dest', {}],
  ])('%s is still served but never re-issues the session cookie, so it cannot undo a logout', async (_label, headers) => {
    const res = await proxy(request('/me', headers), event);
    expect(res?.status).toBe(200);
    expect(sessionCookies(res)).toEqual([]);
  });
});

describe('extendsSession', () => {
  it.each([
    [DOCUMENT, true],
    [{ 'sec-fetch-dest': 'document' }, true],
    [FETCH, false],
    [{ 'sec-fetch-dest': 'image' }, false],
    [{ ...DOCUMENT, 'sec-purpose': 'prefetch' }, false],
    [{ ...DOCUMENT, 'sec-purpose': 'prefetch;prerender' }, false],
    [{ ...DOCUMENT, purpose: 'Prefetch' }, false],
    [{}, false],
  ])('%o → %s', (headers, expected) => {
    expect(extendsSession(request('/me', headers))).toBe(expected);
  });
});

describe('withoutSessionRefresh', () => {
  it('drops plain, secure and chunked session cookies but keeps every other cookie', () => {
    const res = NextResponse.next();
    for (const cookie of [
      'theme=red; Path=/',
      'authjs.session-token=a; Path=/',
      '__Secure-authjs.session-token=b; Path=/; Secure',
      'authjs.session-token.0=c; Path=/',
      'authjs.session-token.1=d; Path=/',
      'authjs.callback-url=x; Path=/',
    ]) {
      res.headers.append('set-cookie', cookie);
    }
    expect(withoutSessionRefresh(res).headers.getSetCookie()).toEqual(['theme=red; Path=/', 'authjs.callback-url=x; Path=/']);
  });

  it('leaves a response without a session cookie untouched', () => {
    const res = NextResponse.next();
    res.headers.append('set-cookie', 'theme=blue; Path=/');
    expect(withoutSessionRefresh(res)).toBe(res);
    expect(res.headers.getSetCookie()).toEqual(['theme=blue; Path=/']);
  });

  it('passes through an empty response', () => {
    expect(withoutSessionRefresh(undefined)).toBeUndefined();
  });
});
