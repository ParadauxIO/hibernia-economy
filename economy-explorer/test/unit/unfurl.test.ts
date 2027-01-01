import { beforeEach, describe, expect, it, vi } from 'vitest';
import { NextRequest, type NextFetchEvent } from 'next/server';

const { identity, claim } = vi.hoisted(() => ({ identity: vi.fn(), claim: vi.fn() }));
vi.mock('@/lib/requestRateLimit', () => ({ checkAccountRateLimit: async () => null }));
vi.mock('@/lib/auth/authjs', () => ({ auth: (handler: unknown) => handler }));
vi.mock('@/lib/sql/identity', () => ({ findIdentityBySub: identity, upsertIdentity: vi.fn() }));
vi.mock('@/lib/unfurlBudget', () => ({ claimUnfurlCard: claim }));
import proxy from '@/proxy';
import { cardTarget, unfurlAgent, unfurlHtml, unfurlTarget } from '@/lib/unfurl';
import { THEMES, type Theme } from '@/lib/themes';
import { metrics, resetMetricsForTests } from '@/lib/metrics';

const DISCORD = 'Mozilla/5.0 (compatible; Discordbot/2.0; +https://discordapp.com)';
const BROWSER = 'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/130 Safari/537.36';
const event = {} as NextFetchEvent;
function request(path: string, ua: string, headers: Record<string, string> = {}) {
  return Object.assign(new NextRequest(`http://localhost${path}`, { headers: { 'user-agent': ua, ...headers } }), { auth: null });
}
const LIVE = { allowed: true, outcome: 'new', used: 7, limit: 200 } as const;
beforeEach(() => { vi.clearAllMocks(); resetMetricsForTests(); claim.mockResolvedValue(LIVE); });
const count = async (name: string, labels: Record<string, string>) =>
  (await metrics().registry.getSingleMetric(name)!.get()).values.find((v) => Object.entries(labels).every(([k, x]) => v.labels[k] === x))?.value ?? 0;

describe('unfurlTarget', () => {
  it.each([
    ['/players/Alice', 'Player', 'Alice', '/players/Alice/opengraph-image'],
    ['/firms/Acme%20Corp', 'Firm', 'Acme Corp', '/firms/Acme%20Corp/opengraph-image'],
    ['/accounts/42', 'Account', 'Account #42', '/accounts/42/opengraph-image'],
    ['/chestshop/items/minecraft%3Aoak_log', 'Item', 'Oak Log', '/chestshop/items/minecraft%3Aoak_log/opengraph-image'],
    ['/market', 'Economy', 'Market', '/market/opengraph-image'],
    ['/economy/wealth/', 'Economy', 'Wealth', '/economy/wealth/opengraph-image'],
  ])('%s', (path, eyebrow, title, card) => {
    expect(unfurlTarget(path)).toMatchObject({ eyebrow, title, card });
  });

  it.each([
    // Gated by permission or firm membership, or private to the viewer.
    '/transactions', '/transactions/5', '/chestshop/sales', '/chestshop/firms/3', '/firms/Acme/financials', '/firms/Acme/members',
    '/me', '/me/transactions', '/admin', '/gov', '/search',
    // Malformed: never echoed back.
    '/players/not%20a%20name', '/players/%E0%A4%A', '/accounts/0', '/accounts/abc', '/firms/a%0Ab', `/firms/${'x'.repeat(65)}`,
  ])('declines %s', (path) => {
    expect(unfurlTarget(path)).toBeNull();
  });

  it('maps only unfurlable card URLs back to their page', () => {
    expect(cardTarget('/players/Alice/opengraph-image')).toMatchObject({ path: '/players/Alice', kind: 'player' });
    expect(cardTarget('/chestshop/items/DIAMOND/opengraph-image')).toMatchObject({ path: '/chestshop/items/DIAMOND', kind: 'item' });
    expect(cardTarget('/money-flow/opengraph-image')).toMatchObject({ path: '/money-flow', kind: 'money-flow' });
    expect(cardTarget('/economy/wealth/opengraph-image')?.kind).toBe('economy-wealth');
    expect(cardTarget('/accounts/0/opengraph-image')).toBeNull();
    expect(cardTarget('/transactions/5/opengraph-image')).toBeNull();
    expect(cardTarget('/me/opengraph-image')).toBeNull();
    expect(cardTarget('/players/Alice')).toBeNull();
  });

  it('labels clients by a bounded crawler family', () => {
    expect(unfurlAgent(DISCORD)).toBe('discordbot');
    expect(unfurlAgent('Slackbot-LinkExpanding 1.0')).toBe('slackbot');
    expect(unfurlAgent('python-requests/2.32')).toBe('other');
    expect(unfurlAgent(null)).toBe('other');
  });
});

describe('unfurlHtml', () => {
  it('builds tags from the URL and brand only, escaped', () => {
    const html = unfurlHtml(unfurlTarget('/firms/%3Cb%3E%22Tom%27s%22%20%26%20Co')!, 'https://eco.example', 'blue');
    expect(html).toContain('<meta property="og:title" content="&#60;b&#62;&#34;Tom&#39;s&#34; &#38; Co · Firm">');
    expect(html).toContain('<meta property="og:image" content="https://eco.example/firms/%3Cb%3E%22Tom%27s%22%20%26%20Co/opengraph-image">');
    expect(html).toContain('content="summary_large_image"');
    expect(html).not.toMatch(/<b>|\$\d/);
  });

  it('points every page at its own live card', () => {
    const html = unfurlHtml(unfurlTarget('/market')!, 'https://eco.example', 'red');
    expect(html).toContain('<meta property="og:image" content="https://eco.example/market/opengraph-image">');
    expect(html).toContain('StateCraft Economy Explorer');
  });

  it('colours the card stripe for each brand', () => {
    const stripe = (theme: Theme) => /theme-color" content="([^"]+)"/.exec(unfurlHtml(unfurlTarget('/market')!, 'https://eco.example', theme))?.[1];
    expect(THEMES.map(stripe)).toEqual(['#4c8dff', '#e5484d', '#ebb747']);
  });
});

describe('proxy', () => {
  it.each([['yellow', 'theme=yellow'], ['clear', 'theme=;']])('previews the %s theme through a cookie', async (theme, cookie) => {
    const response = await proxy(request(`/?theme=${theme}&q=1`, 'Mozilla/5.0'), event);
    expect(response?.status).toBe(307);
    expect(new URL(response!.headers.get('location')!).search).toBe('?q=1');
    expect(response?.headers.get('set-cookie')).toContain(cookie);
  });

  it('answers a chat crawler with tags, before any identity or data read', async () => {
    const response = await proxy(request('/players/Alice', DISCORD), event);
    expect(response?.status).toBe(200);
    expect(response?.headers.get('content-type')).toContain('text/html');
    expect(response?.headers.get('cache-control')).toBe('no-store');
    expect(await response!.text()).toContain('/players/Alice/opengraph-image');
    expect(identity).not.toHaveBeenCalled();
    expect(claim).not.toHaveBeenCalled();
  });

  it.each([
    ['a browser', '/players/Alice', BROWSER, {}],
    ['a crawler on a gated page', '/transactions/5', DISCORD, {}],
    ['a crawler on a private page', '/me', DISCORD, {}],
    ['a session cookie (takes the signed-in path)', '/players/Alice', DISCORD, { cookie: 'authjs.session-token=forged' }],
  ])('still redirects %s', async (_, path, ua, headers) => {
    const response = await proxy(request(path, ua, headers), event);
    expect(response?.status).toBe(307);
    expect(response?.headers.get('location')).toContain('/access?callbackUrl=');
  });

  it('renders the live card for any anonymous client within budget', async () => {
    const response = await proxy(request('/accounts/3/opengraph-image', BROWSER), event);
    expect(claim).toHaveBeenCalledWith('/accounts/3');
    expect(response?.headers.get('x-middleware-next')).toBe('1');
  });

  it('budgets economy page cards the same way', async () => {
    const response = await proxy(request('/economy/wealth/opengraph-image', DISCORD), event);
    expect(claim).toHaveBeenCalledWith('/economy/wealth');
    expect(response?.headers.get('x-middleware-next')).toBe('1');
  });

  it('keeps gated pages\' cards behind sign-in', async () => {
    const response = await proxy(request('/transactions/5/opengraph-image', DISCORD), event);
    expect(claim).not.toHaveBeenCalled();
    expect(response?.status).toBe(307);
  });

  it('swaps in the data-free card once the budget is spent', async () => {
    claim.mockResolvedValue({ allowed: false, outcome: 'exhausted', used: 200, limit: 200 });
    const response = await proxy(request('/accounts/3/opengraph-image', DISCORD), event);
    expect(await count('explorer_unfurl_cards_total', { page: 'account', agent: 'discordbot', outcome: 'exhausted' })).toBe(1);
    expect(response?.headers.get('x-middleware-next')).toBeNull();
    expect(response?.headers.get('x-middleware-rewrite')).toBe('http://localhost/unfurl/card?path=%2Faccounts%2F3');
  });

  it('counts and logs every anonymous card request with its client', async () => {
    const log = vi.spyOn(console, 'log').mockImplementation(() => {});
    try {
      await proxy(request('/players/Alice/opengraph-image', 'python-requests/2.32'), event);
      await proxy(request('/players/Alice/opengraph-image', DISCORD), event);
      expect(await count('explorer_unfurl_cards_total', { page: 'player', agent: 'other', outcome: 'new' })).toBe(1);
      expect(await count('explorer_unfurl_cards_total', { page: 'player', agent: 'discordbot', outcome: 'new' })).toBe(1);
      expect(await count('explorer_unfurl_budget_used', {})).toBe(7);
      expect(await count('explorer_unfurl_budget_limit', {})).toBe(200);
      const lines = log.mock.calls.map(([line]) => JSON.parse(String(line))).filter((l) => l.kind === 'unfurl-card');
      expect(lines[0]).toMatchObject({ path: '/players/Alice/opengraph-image', page: 'player', outcome: 'new', used: 7, limit: 200, ua: 'python-requests/2.32', agent: 'other' });
      expect(lines[0]).toHaveProperty('ip');
    } finally {
      log.mockRestore();
    }
  });

  it('counts tag pages served to crawlers', async () => {
    await proxy(request('/economy/wealth', DISCORD), event);
    expect(await count('explorer_unfurl_pages_total', { page: 'economy-wealth', agent: 'discordbot' })).toBe(1);
  });

  it('keeps the data-free card public', async () => {
    const response = await proxy(request('/unfurl/card?path=%2Fmarket', BROWSER), event);
    expect(response?.headers.get('x-middleware-next')).toBe('1');
  });
});
