import { NextResponse, type NextRequest, type NextFetchEvent } from 'next/server';
import { createRequestBlocker } from '@/lib/requestBlocking';
import { auth } from '@/lib/auth/authjs';
import { normalizeCapability } from '@/lib/auth/capabilities';
import { isPublicExplorerPath, validMinecraftUuid } from '@/lib/auth/routeAccess';
import { findIdentityBySub } from '@/lib/sql/identity';
import { isQuietPath, loggableQuery } from '@/lib/accessLog';
import { checkAccountRateLimit } from '@/lib/requestRateLimit';
import { cardTarget, fallbackCardUrl, isUnfurlAgent, unfurlAgent, unfurlHtml, unfurlTarget } from '@/lib/unfurl';
import { metrics } from '@/lib/metrics';
import { claimUnfurlCard, type UnfurlClaim } from '@/lib/unfurlBudget';
import { siteUrl } from '@/lib/siteUrl';
import { buildCspReportOnly, generateNonce } from '@/lib/csp';
import { CUSTOMER_PARAM, LINK_COOKIE_MAX_AGE, LINK_PARAM, connectAppId, isLinkToken, linkCookieName } from '@/lib/developerApps/connectLink';

const blockRequest = createRequestBlocker(process.env);

/** Directory pagination requires sign-in; protected data also requires a link. */
const authenticatedPage = auth(async (req, event: NextFetchEvent) => {
  void event;
  const api = req.nextUrl.pathname.startsWith('/api/');
  const callbackUrl = req.nextUrl.pathname + req.nextUrl.search;
  if (!req.auth?.keycloakSub) {
    if (api) return NextResponse.json({ error: 'Sign in required.' }, { status: 401, headers: { 'Cache-Control': 'private, no-store' } });
    return accessPrompt(req, callbackUrl);
  }
  const limited = await checkAccountRateLimit(req.auth.keycloakSub);
  if (limited) {
    return new NextResponse(limited.status === 429 ? 'Too many requests' : 'Request protection unavailable', {
      status: limited.status,
      headers: { 'Cache-Control': 'private, no-store', 'Retry-After': String(limited.retryAfter) },
    });
  }
  // Later pages of public directories need a verified session, but contain no
  // additional private fields and do not require a linked Minecraft identity.
  if (isPublicExplorerPath(req.nextUrl.pathname)) return handleRequest(req);
  // Only an in-game confirmation can establish a link. Token claims may predate a repair.
  let linked = false;
  try {
    const identity = await findIdentityBySub(req.auth.keycloakSub);
    linked = validMinecraftUuid(identity?.playerUuid);
  } catch {
    return new NextResponse('Identity verification unavailable', { status: 503, headers: { 'Cache-Control': 'no-store' } });
  }
  if (!linked) {
    if (api) return NextResponse.json({ error: 'Linked Minecraft account required.' }, { status: 403, headers: { 'Cache-Control': 'private, no-store' } });
    return accessPrompt(req, callbackUrl);
  }
  return handleRequest(req);
});

function accessPrompt(req: NextRequest, callbackUrl: string) {
  // Redirect before rendering: protected pages and their metadata never execute.
  const url = new URL('/access', req.url);
  url.searchParams.set('callbackUrl', callbackUrl);
  return NextResponse.redirect(url, { headers: { 'Cache-Control': 'private, no-store' } });
}

/**
 * Every response carries a Content-Security-Policy-Report-Only header with a
 * per-request nonce. The nonce and the policy are also set on the request that
 * reaches the app: Next reads the nonce from that header and applies it to its
 * own inline scripts, and the layout reads `x-nonce` for the theme script and
 * the FilterBar style element.
 */
export default async function proxy(req: NextRequest, event: NextFetchEvent) {
  const nonce = generateNonce();
  const policy = buildCspReportOnly({ nonce });
  req.headers.set('x-nonce', nonce);
  req.headers.set('content-security-policy-report-only', policy);
  const res = await route(req, event);
  res?.headers.set('Content-Security-Policy-Report-Only', policy);
  return res;
}

async function route(req: NextRequest, event: NextFetchEvent) {
  const decision = blockRequest(req.headers);
  if (decision.reason) {
    console.log(JSON.stringify({
      ts: new Date().toISOString(), kind: 'blocked', tenant: process.env.TENANT ?? 'unknown',
      method: req.method, path: req.nextUrl.pathname, ip: decision.ip,
      ua: req.headers.get('user-agent') ?? '', reason: decision.reason, status: 403,
    }));
    return new NextResponse('Forbidden', {
      status: 403, headers: { 'Cache-Control': 'no-store', 'Content-Type': 'text/plain' },
    });
  }
  // A customer link's token leaves the address before anything can record it.
  if (req.nextUrl.searchParams.has(LINK_PARAM)) {
    const appId = connectAppId(req.nextUrl.pathname);
    if (appId) return holdLinkToken(req, appId);
  }
  // Pre-consolidation Health bookmarks keep their window on the overview. Done
  // here as a plain HTTP redirect: a redirect() from the page fires after the
  // loading.tsx shell has streamed, so the browser got a 200, a client-side
  // replace AND a <meta refresh> reload of the same target.
  if (req.nextUrl.pathname === '/economy/health') {
    const overview = new URL('/', req.url);
    overview.searchParams.set('days', req.nextUrl.searchParams.get('days') === '7' ? '7' : '30');
    return NextResponse.redirect(overview);
  }
  // Only a recognized fixture role bypasses session verification in test builds.
  const role = req.cookies.get('e2e_viewer')?.value;
  const roleShim = process.env.E2E_TEST_AUTH === '1' && !!role && role !== 'anon' && normalizeCapability(role) !== null;
  if (!isPublicExplorerPath(req.nextUrl.pathname, req.nextUrl.searchParams) && !roleShim) {
    if (!hasSessionCookie(req) && (req.method === 'GET' || req.method === 'HEAD')) {
      const unfurl = await anonymousUnfurl(req);
      if (unfurl) return unfurl;
    }
    const res = await authenticatedPage(req, event);
    return extendsSession(req) ? res : withoutSessionRefresh(res);
  }
  return handleRequest(req);
}

/**
 * Redirects /connect/{appId}?link=… to /connect/{appId}?customer=1 with the token
 * in an HttpOnly cookie (lib/developerApps/connectLink). Nothing on the server
 * changes, and a token that is not one is dropped.
 */
function holdLinkToken(req: NextRequest, appId: string): NextResponse {
  const token = req.nextUrl.searchParams.get(LINK_PARAM);
  const url = new URL(`/connect/${appId}?${CUSTOMER_PARAM}=1`, req.url);
  const res = NextResponse.redirect(url, { headers: { 'Cache-Control': 'private, no-store', 'Referrer-Policy': 'no-referrer' } });
  if (isLinkToken(token)) {
    res.cookies.set(linkCookieName(appId), token, {
      httpOnly: true, sameSite: 'lax', path: '/connect', maxAge: LINK_COOKIE_MAX_AGE,
      secure: process.env.NODE_ENV === 'production',
    });
  } else {
    res.cookies.set(linkCookieName(appId), '', { path: '/connect', maxAge: 0 });
  }
  return res;
}

/**
 * Whether this request may extend the session. Auth.js re-issues the session
 * cookie on every request through `auth()`. A background request that is still
 * in flight when the user logs out (an RSC prefetch, a client-side navigation,
 * a server action, an API call) would land that cookie after the logout cleared
 * it and sign them straight back in (PAR-599). So only a real document load
 * extends the session.
 *
 * Next strips its own router headers (`rsc`, `next-router-prefetch`, …) from the
 * request before the proxy sees it, so a prefetch can't be recognised by those.
 * The browser's Sec-Fetch-Dest survives: fetch()-based requests send `empty`,
 * navigations send `document`. A speculative prerender is a document too, but
 * says so in Sec-Purpose.
 */
export function extendsSession(req: Pick<NextRequest, 'headers'>): boolean {
  if (req.headers.get('sec-fetch-dest') !== 'document') return false;
  const purpose = `${req.headers.get('sec-purpose') ?? ''} ${req.headers.get('purpose') ?? ''}`;
  return !/\bprefetch\b/i.test(purpose);
}

const SESSION_COOKIE = /^(?:__Secure-)?authjs\.session-token(?:\.\d+)?=/;

/** Drop the session cookie Auth.js re-issued on this response, keeping every other cookie. */
export function withoutSessionRefresh<T extends Response | null | undefined | void>(res: T): T {
  if (!res) return res;
  const cookies = res.headers.getSetCookie();
  if (!cookies.some((cookie) => SESSION_COOKIE.test(cookie))) return res;
  res.headers.delete('set-cookie');
  for (const cookie of cookies) {
    if (!SESSION_COOKIE.test(cookie)) res.headers.append('set-cookie', cookie);
  }
  return res;
}

function hasSessionCookie(req: NextRequest) {
  return req.cookies.has('authjs.session-token') || req.cookies.has('__Secure-authjs.session-token');
}

/**
 * Link unfurls for chats (lib/unfurl). A crawler asking for a signed-in page
 * gets Open Graph tags built from the URL alone, never the page. The card
 * image shows what a linked account would see, within the day's anonymous
 * card budget; past it, a data-free card. Everything else still redirects.
 */
async function anonymousUnfurl(req: NextRequest): Promise<NextResponse | null> {
  const { pathname } = req.nextUrl;
  const ua = req.headers.get('user-agent');
  const agent = unfurlAgent(ua);
  const card = cardTarget(pathname);
  if (card) {
    const claim = await claimUnfurlCard(card.path);
    recordCard(req, card.kind, agent, claim);
    return claim.allowed ? handleRequest(req) : NextResponse.rewrite(new URL(fallbackCardUrl(card.path), req.url));
  }
  const target = isUnfurlAgent(ua) ? unfurlTarget(pathname) : null;
  if (!target) return null;
  metrics().unfurlPages.inc({ page: target.kind, agent });
  const theme = (process.env.THEME ?? 'blue').toLowerCase().trim() === 'red' ? 'red' : 'blue';
  return new NextResponse(unfurlHtml(target, siteUrl(), theme), {
    headers: { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store', 'X-Robots-Tag': 'noindex, nofollow' },
  });
}

/**
 * Every anonymous card request is counted and logged with its client, so bulk
 * generation shows up (explorer_unfurl_cards_total, and Loki by ip/ua) well
 * before, and after, the budget runs out.
 */
function recordCard(req: NextRequest, page: string, agent: string, claim: UnfurlClaim) {
  const m = metrics();
  m.unfurlCards.inc({ page, agent, outcome: claim.outcome });
  if (claim.used !== null) m.unfurlBudgetUsed.set(claim.used);
  if (claim.limit !== null) m.unfurlBudgetLimit.set(claim.limit);
  console.log(JSON.stringify({
    ts: new Date().toISOString(), kind: 'unfurl-card', tenant: process.env.TENANT ?? 'unknown',
    path: req.nextUrl.pathname, page, outcome: claim.outcome, used: claim.used, limit: claim.limit,
    ip: blockRequest(req.headers).ip, ua: req.headers.get('user-agent') ?? '', agent,
  }));
}

function handleRequest(req: NextRequest) {
  const start = Date.now();
  const ua = req.headers.get('user-agent') ?? '';
  const ip = blockRequest(req.headers).ip;
  const hasSession = hasSessionCookie(req);

  // Theme preview override: ?theme=red|blue sets a cookie and redirects to
  // the same path without the param so the layout (which reads cookies on
  // the next render) picks it up. ?theme=clear drops the cookie.
  const themeParam = req.nextUrl.searchParams.get('theme');
  if (themeParam === 'red' || themeParam === 'blue' || themeParam === 'clear') {
    const url = req.nextUrl.clone();
    url.searchParams.delete('theme');
    const redirect = NextResponse.redirect(url);
    if (themeParam === 'clear') {
      redirect.cookies.delete('theme');
    } else {
      redirect.cookies.set('theme', themeParam, {
        path: '/',
        sameSite: 'lax',
        maxAge: 60 * 60 * 24 * 30,
      });
    }
    return redirect;
  }

  const res = NextResponse.next({ request: { headers: req.headers } });
  if (isQuietPath(req.nextUrl.pathname)) return res;

  // Structured access log — one line, JSON, picked up by Loki/Grafana.
  console.log(
    JSON.stringify({
      ts: new Date().toISOString(),
      kind: 'access',
      tenant: process.env.TENANT ?? 'unknown',
      method: req.method,
      path: req.nextUrl.pathname,
      query: loggableQuery(req.nextUrl.pathname, req.nextUrl.search),
      ip,
      ua,
      hasSession,
      // Middleware's own synchronous work only — not request/render time.
      mwMs: Date.now() - start,
    }),
  );

  return res;
}

export const config = {
  matcher: [
    // Include auth endpoints so blocks precede session work. Keep liveness public.
    // /metrics is bearer-token protected in its route handler; skipping the proxy
    // keeps Prometheus scrapes out of the access log and the UA/IP denylist.
    '/((?!_next/static|favicon\\.ico$|robots\\.txt$|healthz$|metrics$).*)',
  ],
};
