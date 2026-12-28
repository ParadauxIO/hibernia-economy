import { test as base, expect, type BrowserContext } from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';
import { randomUUID } from 'node:crypto';
import mysql, { type Connection } from 'mysql2/promise';
import { encode } from 'next-auth/jwt';
import { seedLink } from './seed-link';
import { visit } from './helpers';
import { testDbOptions } from '../integration/db';
import { assertDisposableDb } from '../integration/disposableDb';

// The approval and registration pages with real sessions, proxy and database.
// treasury-rest-api is not part of this run, so a decision or registration stops
// at the client's "not configured" answer; test/integration/developerAppsPlayer.test.ts
// covers what is sent and what happens after.
const secret = process.env.E2E_AUTH_SECRET;
const baseURL = process.env.E2E_BASE_URL ?? 'http://127.0.0.1:3100';
const bin = (uuid: string) => Buffer.from(uuid.replaceAll('-', ''), 'hex');

async function signIn(context: BrowserContext, uuid: string) {
  await seedLink(`apps-${uuid}`, uuid);
  const name = 'authjs.session-token';
  const token = await encode({ secret: secret!, salt: name, token: { identityVersion: 1, sub: `apps-${uuid}`, minecraftUuid: uuid, minecraftName: 'Dev' } });
  await context.clearCookies();
  await context.addCookies([{ name, value: token, url: baseURL, httpOnly: true, sameSite: 'Lax' }]);
}

type Fixture = { conn: Connection; developer: string; player: string; app: string; accountId: number };
const test = base.extend<{ fx: Fixture }>({
  fx: async ({}, use) => {
    assertDisposableDb();
    const conn = await mysql.createConnection(testDbOptions());
    const developer = randomUUID(), player = randomUUID(), app = randomUUID();
    await conn.query("INSERT INTO explorer_role (player_uuid_bin, role) VALUES (?, 'admin')", [bin(developer)]);
    const [account] = await conn.query<mysql.ResultSetHeader>(
      "INSERT INTO accounts (account_type, owner_uuid_bin, display_name) VALUES ('PERSONAL', ?, ?)", [bin(developer), developer]);
    const [row] = await conn.query<mysql.ResultSetHeader>(
      'INSERT INTO developer_app (public_id, responsible_uuid_bin) VALUES (?, ?)', [app, bin(developer)]);
    await conn.query(`INSERT INTO developer_app_version (app_id, state, name, description, permissions, permission_reason,
        support_contact, discord_handle, backup_contact, hosting_provider)
      VALUES (?, 'DRAFT', 'Corner Shop Till', 'Takes payments for the corner shop.', 'balance.read,payments.create',
        'To charge customers.', 'help@shop.example', 'shopkeeper', 'backup@shop.example', 'Example Host')`, [row.insertId]);
    try {
      await use({ conn, developer, player, app, accountId: account.insertId });
    } finally {
      await conn.query('DELETE FROM developer_app_link WHERE app_id = ?', [row.insertId]);
      await conn.query('DELETE FROM developer_app_version WHERE app_id = ?', [row.insertId]);
      await conn.query('DELETE FROM developer_app WHERE app_id = ?', [row.insertId]);
      await conn.query('DELETE FROM accounts WHERE account_id = ?', [account.insertId]);
      for (const uuid of [developer, player]) {
        await conn.query('DELETE FROM explorer_role WHERE player_uuid_bin = ?', [bin(uuid)]);
        await conn.query('DELETE FROM explorer_identity WHERE player_uuid_bin = ?', [bin(uuid)]);
      }
      await conn.end();
    }
  },
});

test.skip(!secret, 'Needs the managed app’s AUTH_SECRET.');
test.beforeEach(async ({ context }) => { await context.clearCookies(); });

test('a customer link keeps its token out of the address, through sign-in to the approval page', async ({ context, page, fx }) => {
  const token = `e2e-${randomUUID().replaceAll('-', '')}`;
  const [app] = await fx.conn.query<mysql.RowDataPacket[]>('SELECT app_id FROM developer_app WHERE public_id = ?', [fx.app]);
  await fx.conn.query(`INSERT INTO developer_app_link (app_id, token_hash, customer_ref, expires_at)
    VALUES (?, UNHEX(SHA2(?, 256)), 'order-77', NOW() + INTERVAL 1 DAY)`, [app[0]!.app_id, token]);
  // Signed out: the token is held in a cookie and the way back carries none of it.
  await page.goto(`/connect/${fx.app}?link=${token}`);
  await expect(page).toHaveURL(/\/access\?callbackUrl=/);
  expect(page.url()).not.toContain(token);
  const held = (await context.cookies()).find((c) => c.name === `app_link_${fx.app}`);
  expect(held).toMatchObject({ value: token, httpOnly: true, path: '/connect' });

  const callback = new URL(page.url()).searchParams.get('callbackUrl')!;
  expect(callback).toBe(`/connect/${fx.app}?customer=1`);
  const session = held!;
  await signIn(context, fx.developer);
  await context.addCookies([session]);
  const response = await page.goto(callback);
  expect(response!.headers()['referrer-policy']).toBe('same-origin');
  expect(response!.headers()['x-frame-options']).toBe('DENY');
  expect(await page.content()).not.toContain(token);

  await expect(page.getByRole('heading', { name: 'Corner Shop Till' })).toBeVisible();
  await expect(page.getByText('Not reviewed', { exact: true })).toBeVisible();
  await expect(page.getByText('order-77')).toBeVisible();
  await expect(page.getByText('Pay money out of this account, up to the limits you set.')).toBeVisible();
  await expect(page.getByLabel('Account to connect')).toContainText(`#${fx.accountId}`);
  const results = await new AxeBuilder({ page }).include('.da-connect').analyze();
  expect(results.violations).toEqual([]);
  expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)).toBeLessThanOrEqual(1);

  // Looking at the page made nothing; approving needs both limits.
  await page.getByRole('button', { name: 'Approve' }).click();
  await expect(page.getByLabel('Most per payment')).toBeFocused();
  await page.getByLabel('Most per payment').fill('10');
  await page.getByLabel('Most per day').fill('50');
  await page.getByRole('button', { name: 'Approve' }).press('Enter');
  await expect(page.getByRole('alert').filter({ hasText: 'not configured' })).toBeVisible();
  const [grants] = await fx.conn.query<mysql.RowDataPacket[]>('SELECT COUNT(*) AS n FROM developer_app_grant');
  expect(Number(grants[0]!.n)).toBe(0);
});

test('registering is open to the preview permission and a 404 for everyone else', async ({ context, page, fx }) => {
  await signIn(context, fx.developer);
  await visit(page, '/me/developer/apps/new');
  await page.getByLabel('Name', { exact: true }).fill('Ticket booth');
  await page.getByLabel('What the app does').fill('Sells tickets.');
  await page.getByRole('checkbox', { name: /^Payments/ }).check();
  await page.getByLabel('Why it needs them').fill('To charge for tickets.');
  await page.getByLabel('Support contact').fill('help@booth.example');
  await page.getByLabel('Your Discord username').fill('booth');
  await page.getByLabel('Backup contact').fill('backup@booth.example');
  await page.getByLabel('Hosting provider').fill('Example Host');
  await page.getByRole('button', { name: 'Register app' }).click();
  await expect(page.getByRole('alert').filter({ hasText: 'not configured' })).toBeVisible();

  await visit(page, `/me/developer/apps/${fx.app}`);
  await expect(page.getByRole('heading', { name: 'Corner Shop Till', level: 1 })).toBeVisible();
  await visit(page, '/me/developer');
  await expect(page.getByRole('button', { name: 'Issue key', exact: true })).toBeVisible();

  await signIn(context, fx.player);
  for (const path of ['/me/developer/apps', '/me/developer/apps/new', `/me/developer/apps/${fx.app}`,
    '/me/developer/apps/terms', '/me/developer/apps/guide', '/me/apps', `/connect/${fx.app}`]) {
    await page.goto(path);
    await expect(page.getByRole('heading', { name: 'Page not found' }), path).toBeVisible();
  }
  await visit(page, '/me/developer');
  await expect(page.getByRole('button', { name: 'Issue key', exact: true })).toHaveCount(0);
  await expect(page.getByRole('link', { name: 'Connected apps' })).toHaveCount(0);
  for (const path of ['/docs/developer-terms', '/docs/developer-apps']) {
    await page.goto(path);
    await expect(page.getByRole('heading', { name: 'Page not found' }), path).toBeVisible();
  }
});
