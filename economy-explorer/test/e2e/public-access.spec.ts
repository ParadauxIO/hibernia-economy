import { encode } from 'next-auth/jwt';
import { test, expect } from '@playwright/test';
import { visit, GATE } from './helpers';

test.beforeEach(async ({ context }) => { await context.clearCookies(); });

test('visitors can browse the overview, directories and docs without balances', async ({ page }) => {
  for (const path of ['/', '/players', '/firms', '/accounts', '/docs']) {
    await visit(page, path);
    await expect(page.locator(GATE)).toHaveCount(0);
    await expect(page.getByRole('button', { name: 'Log in', exact: true })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /^Balance\b/ })).toHaveCount(0);
  }
  await visit(page, '/accounts?sort=-balance&f=balance:gt:10000');
  await expect(page.getByRole('columnheader', { name: /^Balance\b/ })).toHaveCount(0);
  await page.locator('table tbody a').first().click();
  await expect(page.getByRole('heading', { name: 'There’s more to explore' })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Log in or create an account' })).toBeVisible();
  await page.getByRole('link', { name: 'Read the docs' }).click();
  await expect(page).toHaveURL(/\/docs$/);
});

test('protected pages offer login while API and export data remain blocked', async ({ page, context }) => {
  for (const path of ['/players/Alice', '/firms/Acme%20Corp', '/accounts/3', '/transactions', '/me', '/market', '/gov', '/admin']) {
    await visit(page, path);
    await expect(page.getByRole('heading', { name: 'There’s more to explore' })).toBeVisible();
    await expect(page.locator('table')).toHaveCount(0);
    await expect(page.getByRole('group', { name: 'Account summary' })).toHaveCount(0);
    await expect(page.getByText('Firm balance', { exact: false })).toHaveCount(0);
  }
  // Share the browser's cleared cookies; the standalone request fixture retains
  // the linked visitor storage state configured by managed CI runs.
  expect((await context.request.get('/api/export/accounts')).status()).toBe(401);
  expect((await context.request.get('/api/preview/account/1')).status()).toBe(401);
});


test('logging out removes directory and personal balances', async ({ page, context, baseURL }) => {
  test.skip(!process.env.E2E_AUTH_SECRET, 'requires a disposable signed test session');
  const name = baseURL!.startsWith('https:') ? '__Secure-authjs.session-token' : 'authjs.session-token';
  const token = await encode({ secret: process.env.E2E_AUTH_SECRET!, salt: name, token: { identityVersion: 1,
    sub: 'e2e-access-alice', minecraftUuid: '00000000-0000-0000-0000-00000000a1ce', minecraftName: 'Alice',
  } });
  await context.addCookies([{ name, value: token, url: baseURL!, httpOnly: true, sameSite: 'Lax' }]);
  // The app clears its real session; only the external IdP's logout return is stubbed.
  await page.route('https://identity.example.test/**/logout?**', route =>
    route.fulfill({ status: 302, headers: { location: baseURL! } }));
  await visit(page, '/accounts');
  await expect(page.getByRole('columnheader', { name: /^Balance\b/ })).toBeVisible();
  await expect(page.locator('.shell-account-balance')).toBeVisible();
  await page.getByRole('button', { name: /personal balance/ }).click();
  await page.getByRole('menuitem', { name: 'Log out', exact: true }).click();
  await expect(page.getByRole('button', { name: 'Log in', exact: true })).toBeVisible();
  await visit(page, '/accounts');
  await expect(page.getByRole('columnheader', { name: /^Balance\b/ })).toHaveCount(0);
  await expect(page.locator('.shell-account-balance')).toHaveCount(0);
});

test('a prefetch still in flight at logout cannot sign the user back in (PAR-599)', async ({ playwright, baseURL }) => {
  test.skip(!process.env.E2E_AUTH_SECRET, 'requires a disposable signed test session');
  // Auth.js re-issues the session cookie on every protected request. A prefetch
  // that is still in flight when the user logs out would land that cookie after
  // the logout cleared it, signing them back in. Only document loads may extend it.
  const name = baseURL!.startsWith('https:') ? '__Secure-authjs.session-token' : 'authjs.session-token';
  const token = await encode({ secret: process.env.E2E_AUTH_SECRET!, salt: name, token: { identityVersion: 1,
    sub: 'e2e-access-alice', minecraftUuid: '00000000-0000-0000-0000-00000000a1ce', minecraftName: 'Alice',
  } });
  const api = await playwright.request.newContext({ baseURL: baseURL!, extraHTTPHeaders: { cookie: `${name}=${token}` } });
  const sessionCookies = (headers: { name: string; value: string }[]) =>
    headers.filter((h) => h.name.toLowerCase() === 'set-cookie' && h.value.startsWith(`${name}=`));
  try {
    // Control: a navigation is authorised and extends the session, so the
    // assertion below is about the real refresh, not a request that never had one.
    const navigation = await api.get('/market', { maxRedirects: 0, headers: { 'sec-fetch-dest': 'document', 'sec-fetch-mode': 'navigate' } });
    expect(navigation.status()).toBe(200);
    expect(sessionCookies(navigation.headersArray())).toHaveLength(1);

    // A background fetch() — what an RSC prefetch looks like by the time it reaches
    // the proxy, which never sees Next's own router headers.
    const prefetch = await api.get('/market', { maxRedirects: 0, headers: { 'sec-fetch-dest': 'empty', 'sec-fetch-mode': 'cors' } });
    expect(prefetch.status()).toBe(200);
    expect(sessionCookies(prefetch.headersArray())).toEqual([]);
  } finally {
    await api.dispose();
  }
});

for (const directory of ['/accounts', '/players', '/firms']) {
  test(`directory pagination requires a real session: ${directory}`, async ({ page, context, baseURL }) => {
    const target = `${directory}?page=2&sort=name`;
    for (const cookie of ['', 'forged-session']) {
      await context.clearCookies();
      if (cookie) await context.addCookies([{ name: 'authjs.session-token', value: cookie, url: baseURL! }]);
      const response = await context.request.get(target, { maxRedirects: 0, headers: { RSC: '1', 'Next-Router-Prefetch': '1' } });
      expect(response.status()).toBe(307);
      const location = response.headers().location;
      expect(location).toBeTruthy();
      // Next's production server can return a relative Location header.
      const destination = new URL(location!, response.url());
      expect(destination.pathname).toBe('/access');
      expect(destination.searchParams.get('callbackUrl')).toBe(target);
    }
    await context.clearCookies();
    await visit(page, target);
    await expect(page.getByText('The first page of each directory is public.', { exact: false })).toBeVisible();
    await expect(page.locator('table')).toHaveCount(0);
    await expect(page.getByRole('button', { name: 'Log in or create an account' })).toBeVisible();
    await visit(page, `${directory}?page=1`);
    await expect(page.locator(GATE)).toHaveCount(0);
  });
}

test('legacy cookies expire and fresh sessions on two devices retain the confirmed link', async ({ browser, baseURL }) => {
  test.skip(!process.env.E2E_LINKED_STORAGE, 'requires managed disposable fixtures');
  const name = 'authjs.session-token';
  for (const version of [undefined, 1, 1]) {
    const device = await browser.newContext();
    try {
      const value = await encode({ secret: process.env.E2E_AUTH_SECRET!, salt: name, token: {
        sub: 'e2e-access-alice', identityVersion: version,
        minecraftUuid: '00000000-0000-0000-0000-00000000ffff',
      } });
      await device.addCookies([{ name, value, url: baseURL!, httpOnly: true }]);
      const page = await device.newPage();
      await page.goto(baseURL + '/link');
      if (!version) {
        await expect(page.getByText('Sign in first, then come back here to generate a code.')).toBeVisible();
      } else {
        await expect(page.getByText('00000000-0000-0000-0000-00000000a1ce')).toBeVisible();
        await page.reload();
        await expect(page.getByRole('heading', { name: 'Already linked' })).toBeVisible();
      }
    } finally { await device.close(); }
  }
});
