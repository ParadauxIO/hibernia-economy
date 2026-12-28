import { test, expect, type APIRequestContext, type BrowserContext, type Page } from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';
import { execFile } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { promisify } from 'node:util';
import { type Connection } from 'mysql2/promise';
import { bin, expectNoSidewaysScroll, openDb, rows, signIn, watch } from './support';

// The developer app journey (wiki/developer-apps.md) on the live stack: Explorer
// writes through the real REST API with a SERVICE key, the app calls that API
// over HTTP, players are real, and every money outcome is read from the ledger.
// The steps build on each other, so they run in order and stop at a failure.
test.describe.configure({ mode: 'serial' });

/** Public addresses standing in for what the gateway reports. Nothing connects to them. */
const ADDRESS = {
  developer: '93.184.216.10', reviewer: '93.184.216.20', customer: '93.184.216.30',
  tracer: '93.184.216.40', ordinary: '93.184.216.50', server: '151.101.1.10', stranger: '151.101.65.20',
};
const GATEWAY = 'X-Envoy-External-Address';

type Role = 'developer' | 'reviewer' | 'customer' | 'tracer' | 'ordinary';
type Player = { uuid: string; name: string; account: number };

const ROLE_PERMISSIONS: Record<Role, string[]> = {
  // The developer can review too, to show that their own app is still out of reach.
  developer: ['apps.preview', 'apps.review'],
  reviewer: ['apps.preview', 'apps.review', 'apps.suspend'],
  customer: ['apps.preview'],
  tracer: ['apps.preview', 'apps.trace', 'api_keys.read', 'transactions.read'],
  ordinary: [],
};

const APP = {
  name: 'Corner Till', description: 'Takes payments at the corner shop.', reason: 'To charge customers at the till.',
  returnUrl: 'https://shop.example.com/return', support: 'support-4417@shop.example', discord: 'till-keeper-4417',
  backup: 'backup-4417@shop.example', host: 'Example Hosting',
};

let db: Connection;
let players: Record<Role, Player>;
const contexts = {} as Record<Role, BrowserContext>;
const pages = {} as Record<Role, Page>;
let api: APIRequestContext;
const errors: string[] = [];

// What the journey has made so far.
let appId = '';
let credential = '';
let grantId = '';
let paymentTxn = 0;

async function flag(name: string, on: boolean) {
  await db.execute('UPDATE feature_flags SET enabled = ? WHERE name = ?', [on ? 1 : 0, name]);
}

async function mockPlayer(...args: string[]) {
  const port = process.env.DEVSERVER_PORT!;
  const quoted = args.map((a) => (a.includes(' ') ? `'${a}'` : a)).join(' ');
  await promisify(execFile)('sh', ['./gradlew', '-p', 'integration-tests', '--console=plain', '-q',
    ':tests:explorerPlayer', `--args=${quoted}`, `-Dmockclient.port=${port}`, `-Ddevserver.port=${port}`],
  { cwd: process.env.IT_REPO_ROOT!, timeout: 180_000 });
}

async function balance(account: number): Promise<string> {
  const [row] = await rows(db, 'SELECT balance FROM account_balances_mat WHERE account_id = ?', [account]);
  return String(row!.balance);
}

/** A call by the app itself, from its server unless told otherwise. */
function asApp(options: { grant?: string; from?: string; key?: string } = {}) {
  return {
    authorization: `Bearer ${credential}`, [GATEWAY]: options.from ?? ADDRESS.server,
    ...(options.grant && { 'X-Grant-Id': options.grant }),
    ...(options.key && { 'Idempotency-Key': options.key }),
  };
}

async function pay(amount: string, from?: string) {
  const response = await api.post('/api/v1/app/payments', {
    headers: asApp({ grant: grantId, key: randomUUID(), ...(from && { from }) }),
    data: { toAccountId: players.developer.account, amount, memo: `till ${amount}` },
  });
  return { status: response.status(), body: await response.json() };
}

async function customerLink(customerRef: string): Promise<string> {
  const response = await api.post('/api/v1/app/links', { headers: asApp(), data: { customerRef } });
  expect(response.status()).toBe(200);
  return (await response.json()).path as string;
}

async function notFound(page: Page, path: string) {
  await page.goto(path);
  await expect(page.getByRole('heading', { name: 'Page not found' }), path).toBeVisible();
}

async function accessible(page: Page) {
  const results = await new AxeBuilder({ page }).analyze();
  expect(results.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.target.join(' ')).join(', ')}`),
    `axe on ${new URL(page.url()).pathname}`).toEqual([]);
}

/** Axe at desktop width, then no sideways scroll on a phone. */
async function checkPage(page: Page) {
  await accessible(page);
  const size = page.viewportSize()!;
  await page.setViewportSize({ width: 390, height: 844 });
  await expectNoSidewaysScroll(page);
  await page.setViewportSize(size);
}

/** Light, dark and phone images of the page, when IT_SCREENSHOT_DIR asks for them. */
async function shoot(page: Page, name: string) {
  const dir = process.env.IT_SCREENSHOT_DIR;
  if (!dir) return;
  const size = page.viewportSize()!;
  for (const [variant, mode, viewport] of [
    ['light', 'light', size], ['dark', 'dark', size], ['phone', 'dark', { width: 390, height: 844 }],
  ] as const) {
    await page.setViewportSize(viewport);
    await page.evaluate((m) => document.documentElement.setAttribute('data-mode', m), mode);
    // A scrolled full-page capture draws the sticky header part-way down.
    await page.evaluate(() => window.scrollTo(0, 0));
    await page.screenshot({ path: `${dir}/${name}-${variant}.png`, fullPage: true, animations: 'disabled' });
  }
  await page.setViewportSize(size);
  await page.evaluate(() => document.documentElement.setAttribute('data-mode', 'dark'));
}

/** The text of a token or secret shown once under this title. */
async function shownOnce(page: Page, title: string): Promise<string> {
  const panel = page.getByRole('status').filter({ hasText: title });
  await expect(panel).toBeVisible();
  return (await panel.locator('code').innerText()).trim();
}

async function submitForReview(page: Page) {
  await page.getByRole('checkbox', { name: /I accept the/ }).check();
  await page.getByRole('button', { name: 'Submit for review' }).click();
  await expect(page.getByText('Waiting for review', { exact: false }).first()).toBeVisible();
}

test.beforeAll(async ({ browser, playwright }) => {
  test.setTimeout(240_000);
  db = await openDb();
  await flag('treasury.developer_apps', false);
  await flag('treasury.api_activity_log', true);

  const file = process.env.IT_PLAYERS_FILE!;
  await mockPlayer('join', file, 'developer=AppD', 'reviewer=AppR', 'customer=AppC', 'tracer=AppT', 'ordinary=AppO');
  players = JSON.parse(readFileSync(file, 'utf8'));

  for (const role of Object.keys(ROLE_PERMISSIONS) as Role[]) {
    const player = players[role];
    for (const permission of ROLE_PERMISSIONS[role]) {
      const key = `live_apps_${role}`;
      await db.execute('INSERT IGNORE INTO explorer_role_definition (role_key, name) VALUES (?, ?)', [key, key]);
      await db.execute('INSERT IGNORE INTO explorer_role_permission (role_key, permission) VALUES (?, ?)', [key, permission]);
      await db.execute('INSERT IGNORE INTO explorer_role (player_uuid_bin, role) VALUES (?, ?)', [bin(player.uuid), key]);
    }
    const context = await browser.newContext({
      baseURL: process.env.E2E_BASE_URL!, extraHTTPHeaders: { [GATEWAY]: ADDRESS[role] },
    });
    // The app's own site, which the browser returns to after a decision.
    await context.route('https://shop.example.com/**', (route) => route.fulfill({
      contentType: 'text/html', body: '<!doctype html><title>Shop</title><h1>Back at the shop</h1>',
    }));
    watch(context, errors);
    await signIn(context, player.uuid, player.name);
    contexts[role] = context;
    pages[role] = await context.newPage();
    pages[role].on('dialog', (dialog) => void dialog.accept());
  }
  api = await playwright.request.newContext({ baseURL: process.env.E2E_REST_URL! });
});

test.afterEach(() => {
  expect(errors.splice(0)).toEqual([]);
});

test.afterAll(async () => {
  await flag('treasury.developer_apps', false);
  await flag('treasury.api_activity_log', false);
  await Promise.all(Object.values(contexts).map((context) => context.close()));
  await api.dispose();
  await db.end();
});

test('a developer registers an app, staff send it back once and then approve it', async () => {
  const { developer, reviewer } = pages;

  await developer.goto('/me/developer');
  await developer.getByRole('link', { name: 'Your apps' }).click();
  await developer.getByRole('link', { name: 'Register an app' }).click();
  await expect(developer.getByRole('heading', { name: 'Register an app' })).toBeVisible();
  await developer.getByLabel('Name', { exact: true }).fill(APP.name);
  await developer.getByLabel('What the app does').fill(APP.description);
  await developer.getByRole('checkbox', { name: /^Balance/ }).check();
  await developer.getByRole('checkbox', { name: /^Payments/ }).check();
  await developer.getByLabel('Why it needs them').fill(APP.reason);
  await developer.getByLabel('Return URL').fill(APP.returnUrl);
  await developer.getByLabel('Support contact').fill(APP.support);
  await developer.getByLabel('Your Discord username').fill(APP.discord);
  await developer.getByLabel('Backup contact').fill(APP.backup);
  await developer.getByLabel('Hosting provider').fill(APP.host);
  await checkPage(developer);
  await developer.getByRole('button', { name: 'Register app' }).click();
  await expect(developer).toHaveURL(/\/me\/developer\/apps\/[0-9a-f-]{36}$/);
  appId = new URL(developer.url()).pathname.split('/').at(-1)!;
  await expect(developer.getByRole('heading', { name: APP.name, level: 1 })).toBeVisible();

  const [terms] = await Promise.all([
    contexts.developer.waitForEvent('page'),
    developer.getByRole('link', { name: 'developer terms' }).click(),
  ]);
  await expect(terms.getByRole('heading', { name: /^Developer terms/, level: 1 })).toBeVisible();
  await checkPage(terms);
  await terms.close();
  await submitForReview(developer);

  const [accepted] = await rows(db, `SELECT source_ip FROM developer_terms_acceptance
    WHERE player_uuid_bin = ?`, [bin(players.developer.uuid)]);
  expect(accepted!.source_ip).toBe(ADDRESS.developer);

  // Their own app, with the review permission: nothing to decide with.
  await developer.goto(`/admin/apps/${appId}`);
  await expect(developer.getByText('another reviewer has to decide on it', { exact: false })).toBeVisible();
  await expect(developer.getByRole('button', { name: 'Approve', exact: true })).toHaveCount(0);
  await expect(developer.getByRole('button', { name: 'Request changes' })).toHaveCount(0);

  await reviewer.goto('/admin/apps');
  await checkPage(reviewer);
  await reviewer.getByRole('table', { name: 'Review queue' }).getByRole('link', { name: APP.name }).click();
  await expect(reviewer.getByRole('heading', { name: APP.name, level: 1 })).toBeVisible();
  await checkPage(reviewer);
  await reviewer.getByLabel('Note to the developer').fill('Say which shop this is for.');
  await reviewer.getByRole('button', { name: 'Request changes' }).click();
  await expect(reviewer.getByText('Changes requested', { exact: false }).first()).toBeVisible();

  await developer.goto(`/me/developer/apps/${appId}`);
  await expect(developer.getByText('Note from staff: Say which shop this is for.')).toBeVisible();
  await developer.getByLabel('What the app does').fill(`${APP.description} For the Spawn corner shop.`);
  await developer.getByRole('button', { name: 'Save draft' }).click();
  await expect(developer.getByText('Draft saved.', { exact: false })).toBeVisible();
  await submitForReview(developer);
  await checkPage(developer);

  await reviewer.goto(`/admin/apps/${appId}`);
  await reviewer.getByRole('button', { name: 'Approve', exact: true }).click();
  await expect(reviewer.getByRole('heading', { name: 'Approved version' })).toBeVisible();

  const [app] = await rows(db, `SELECT a.live_version_id, v.state, v.description, HEX(v.reviewed_by) AS reviewed_by
    FROM developer_app a JOIN developer_app_version v ON v.version_id = a.live_version_id WHERE a.public_id = ?`, [appId]);
  expect(app).toMatchObject({ state: 'APPROVED', reviewed_by: players.reviewer.uuid.replaceAll('-', '').toUpperCase() });
  expect(app!.description).toContain('Spawn corner shop');
});

test('while the flag is off a player without the preview sees nothing of it', async () => {
  const page = pages.ordinary;
  await page.goto('/me/developer');
  await expect(page.getByRole('heading', { name: 'Webhooks and API', level: 1 })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Issue key', exact: true })).toHaveCount(0);
  await expect(page.getByRole('link', { name: 'Your apps' })).toHaveCount(0);
  await expect(page.getByRole('link', { name: 'Connected apps' })).toHaveCount(0);
  for (const path of ['/me/developer/apps', '/me/developer/apps/new', `/me/developer/apps/${appId}`,
    '/me/developer/apps/terms', '/me/apps', `/connect/${appId}`]) {
    await notFound(page, path);
  }
});

test('the developer sets up a credential, a server address and a webhook', async () => {
  const page = pages.developer;
  await page.goto(`/me/developer/apps/${appId}`);

  await page.getByRole('button', { name: 'New credential' }).click();
  credential = await shownOnce(page, 'Your new app credential');
  expect(credential).toMatch(/^hbapp_\d+_[A-Za-z0-9_-]{43}$/);
  await page.reload();
  await expect(page.getByText(/^Credential #\d+/)).toBeVisible();
  expect(await page.content()).not.toContain(credential.split('_').slice(2).join('_'));

  await page.getByLabel('IP address or range').fill(ADDRESS.server);
  await page.getByRole('button', { name: 'Add address' }).click();
  await expect(page.getByText(`${ADDRESS.server}/32`, { exact: true })).toBeVisible();

  // Left switched off: the test has no endpoint of its own on the public internet.
  await page.getByLabel('Webhook URL').fill('https://example.com/hooks');
  await page.getByRole('checkbox', { name: 'Send events' }).uncheck();
  await page.getByRole('button', { name: 'Save webhook' }).click();
  const secret = await shownOnce(page, 'Webhook signing secret');
  expect(secret.length).toBeGreaterThanOrEqual(32);
  await page.reload();
  await expect(page.getByLabel('Webhook URL')).toHaveValue('https://example.com/hooks');
  expect(await page.content()).not.toContain(secret);
  await checkPage(page);

  const info = await api.get('/api/v1/app', { headers: asApp() });
  expect(info.status()).toBe(200);
  expect(await info.json()).toMatchObject({ appId, status: 'ACTIVE', approved: true });
});

test('a customer approves a link in the browser and confirms it in game', async () => {
  test.setTimeout(240_000);
  const page = pages.customer;
  const path = await customerLink('order-501');
  await page.goto(path);
  await expect(page).toHaveURL(new RegExp(`/connect/${appId}\\?customer=1$`));
  await expect(page.getByRole('heading', { name: APP.name, level: 1 })).toBeVisible();
  await expect(page.getByText(`By ${players.developer.name}`, { exact: true })).toBeVisible();
  await expect(page.getByText('Reviewed by staff', { exact: true })).toBeVisible();
  const asked = page.getByRole('region', { name: 'If you approve, it can' });
  await expect(asked.getByRole('listitem')).toHaveText([
    'See the balance of this account.', 'Pay money out of this account, up to the limits you set.',
  ]);
  await expect(page.getByText('order-501')).toBeVisible();
  await expect(page.getByLabel('Account to connect')).toContainText(`#${players.customer.account}`);
  await checkPage(page);
  await shoot(page, 'approval-customer-link');

  await page.getByLabel('Most per payment').fill('50');
  await page.getByLabel('Most per day').fill('100');
  await page.getByRole('button', { name: 'Approve' }).click();
  await expect(page.getByRole('heading', { name: 'One more step: confirm in game' })).toBeVisible();
  const command = (await page.getByRole('status').locator('code').innerText()).trim();
  expect(command).toMatch(/^\/treasuryapi apps confirm [0-9a-f-]{36}$/);
  grantId = command.split(' ').at(-1)!;
  await expect(page.getByRole('link', { name: 'Return to the app' }))
    .toHaveAttribute('href', `${APP.returnUrl}?status=pending&grant_id=${grantId}`);
  await checkPage(page);
  await shoot(page, 'approval-pending');

  const grant = () => rows(db, 'SELECT status, account_id, payment_limit, daily_limit, customer_ref FROM developer_app_grant WHERE public_id = ?', [grantId]);
  expect((await grant())[0]).toMatchObject({
    status: 'PENDING', account_id: players.customer.account, payment_limit: '50.00', daily_limit: '100.00', customer_ref: 'order-501',
  });
  // Nothing may be spent before the confirmation.
  expect(await pay('1.00')).toMatchObject({ status: 403, body: { error: 'GRANT_NOT_ACTIVE' } });

  await mockPlayer('run', players.customer.name, 'waiting for your approval', 'now has the access', command);
  expect((await grant())[0]).toMatchObject({ status: 'ACTIVE' });
});

test('the app pays, and the customer sees the payment and the exact balances', async () => {
  const before = await balance(players.developer.account);
  expect([await balance(players.customer.account), before]).toEqual(['10000.00', '10000.00']);
  const payment = await pay('12.34');
  expect(payment.status, JSON.stringify(payment.body)).toBe(200);
  paymentTxn = payment.body.txnId;

  const postings = await rows(db, `SELECT account_id, amount FROM ledger_postings WHERE txn_id = ? ORDER BY amount`, [paymentTxn]);
  expect(postings).toEqual([
    { account_id: players.customer.account, amount: '-12.34' },
    { account_id: players.developer.account, amount: '12.34' },
  ]);
  const [txn] = await rows(db, 'SELECT HEX(initiator_uuid_bin) AS initiator FROM ledger_txns WHERE txn_id = ?', [paymentTxn]);
  expect(txn!.initiator).toBe(players.customer.uuid.replaceAll('-', '').toUpperCase());
  expect(await balance(players.customer.account)).toBe('9987.66');
  expect(await balance(players.developer.account)).toBe('10012.34');
  const [record] = await rows(db, 'SELECT source_ip, outcome FROM api_activity WHERE txn_id = ?', [paymentTxn]);
  expect(record).toEqual({ source_ip: ADDRESS.server, outcome: 200 });

  const page = pages.customer;
  await page.goto('/me/developer');
  await page.getByRole('link', { name: 'Connected apps' }).first().click();
  const card = page.getByRole('listitem').filter({ has: page.getByRole('heading', { name: APP.name }) });
  await expect(card.getByText('Connected', { exact: true })).toBeVisible();
  await expect(card.getByText(/Spent today:/)).toContainText('12.34');
  await expect(card.getByRole('link', { name: `Transaction #${paymentTxn}` })).toBeVisible();
  await checkPage(page);

  // Balance and history are read live; the 30-day totals come from rollups and are not asserted.
  const balanceCard = (viewer: Page) => viewer.locator('.metric').filter({ has: viewer.locator('.metric-label', { hasText: 'Balance' }) });
  await page.goto(`/accounts/${players.customer.account}`);
  await expect(balanceCard(page)).toContainText('$9,987.66');
  await expect(page.getByRole('table', { name: 'Transactions' }).getByRole('row').filter({ hasText: `#${paymentTxn}` }))
    .toContainText('−$12.34');
  await pages.developer.goto(`/accounts/${players.developer.account}`);
  await expect(balanceCard(pages.developer)).toContainText('$10,012.34');
});

test('an address the app never declared may read but not pay', async () => {
  const read = await api.get('/api/v1/app/account', { headers: asApp({ grant: grantId, from: ADDRESS.stranger }) });
  expect(read.status()).toBe(200);
  expect(await read.json()).toMatchObject({ accountId: players.customer.account, balance: '9987.66' });
  expect(await pay('1.00', ADDRESS.stranger)).toMatchObject({ status: 403, body: { error: 'ADDRESS_NOT_DECLARED' } });
  expect(await balance(players.customer.account)).toBe('9987.66');
  const [events] = await rows(db, `SELECT COUNT(*) AS n FROM developer_app_event WHERE event_type = 'address.undeclared'`);
  expect(Number(events!.n)).toBe(1);
});

test('the customer lowers a limit, then disconnects the app', async () => {
  const page = pages.customer;
  await page.goto('/me/apps');
  await page.getByRole('button', { name: 'Lower limits' }).click();
  await page.getByLabel('Most per day').fill('20');
  await page.getByRole('button', { name: 'Save limits' }).click();
  await expect(page.getByRole('button', { name: 'Save limits' })).toHaveCount(0);
  await expect.poll(async () => (await rows(db, 'SELECT daily_limit FROM developer_app_grant WHERE public_id = ?', [grantId]))[0]!.daily_limit)
    .toBe('20.00');
  // 12.34 already spent today, so another 10 passes the new cap.
  const over = await pay('10.00');
  expect(over.body.error).toBe('SPENDING_LIMIT_EXCEEDED');

  await page.getByRole('button', { name: `Remove access for ${APP.name}` }).click();
  await expect(page.getByText('No apps are connected.')).toBeVisible();
  await expect(page.getByText('Ended (1)')).toBeVisible();
  expect(await pay('1.00')).toMatchObject({ status: 403, body: { error: 'GRANT_NOT_ACTIVE' } });
  const [grant] = await rows(db, 'SELECT status FROM developer_app_grant WHERE public_id = ?', [grantId]);
  expect(grant!.status).toBe('REVOKED');
  expect(await balance(players.customer.account)).toBe('9987.66');
  expect(await balance(players.developer.account)).toBe('10012.34');
});

test('a tracing admin finds the payment, and an admin without apps.trace sees no address', async () => {
  const { tracer, reviewer } = pages;
  const search = async (type: string, term: string) => {
    await tracer.goto('/admin/apps/activity');
    await tracer.getByLabel('Search by').selectOption({ label: type });
    await tracer.getByLabel('Address, player, app, key or transaction').fill(term);
    await tracer.getByRole('button', { name: 'Search', exact: true }).last().click();
    const found = tracer.getByRole('table', { name: 'Request list' }).locator('tbody tr')
      .filter({ hasText: `#${paymentTxn}` });
    await expect(found, `${type} ${term}`).toContainText(ADDRESS.server);
    await expect(found, `${type} ${term}`).toContainText(APP.name);
  };
  await search('IP address', ADDRESS.server);
  await expect(tracer.getByRole('table', { name: 'Address matches' })).toContainText(APP.name);
  await checkPage(tracer);
  await search('Player', players.customer.name);
  await search('App', appId);
  await search('Transaction', String(paymentTxn));

  await expect.poll(async () => (await rows(db, `SELECT source_ip FROM api_address_usage
    WHERE subject_type = 'APP' ORDER BY source_ip`)).map((r) => r.source_ip)).toEqual([ADDRESS.server, ADDRESS.stranger]);
  await tracer.goto(`/admin/apps/${appId}`);
  const seen = tracer.getByRole('table', { name: 'Address list' }).locator('tbody tr');
  await expect(seen.filter({ hasText: ADDRESS.stranger })).toContainText('Not declared');
  await expect(seen.filter({ hasText: ADDRESS.server })).not.toContainText('Not declared');
  await expect(seen.filter({ hasText: ADDRESS.server })).toContainText('Declared');
  for (const contact of [APP.support, APP.discord, APP.backup]) {
    await expect(tracer.getByText(contact).first()).toBeVisible();
  }
  await checkPage(tracer);

  await reviewer.goto(`/admin/apps/${appId}`);
  await expect(reviewer.getByRole('heading', { name: 'Approved version' })).toBeVisible();
  const html = await reviewer.content();
  for (const hidden of [APP.support, APP.discord, APP.backup, ...Object.values(ADDRESS)]) {
    expect(html, `${hidden} shown without apps.trace`).not.toContain(hidden);
  }
  await reviewer.goto(`/admin/apps/activity?type=txn&q=${paymentTxn}`);
  await expect(reviewer.getByText('Tracing access required')).toBeVisible();
  expect(await reviewer.content()).not.toContain(ADDRESS.server);
});

test('a decline, a used link and a version approved while the page was open', async () => {
  const { customer, developer, reviewer } = pages;
  const grants = async () => Number((await rows(db, 'SELECT COUNT(*) AS n FROM developer_app_grant'))[0]!.n);
  const made = await grants();

  const declined = await customerLink('order-502');
  await customer.goto(declined);
  await customer.getByRole('button', { name: 'Decline' }).click();
  await expect(customer.getByRole('heading', { name: 'Back at the shop' })).toBeVisible();
  expect(customer.url()).toBe(`${APP.returnUrl}?status=declined`);
  expect(await grants()).toBe(made);

  await customer.goto(declined);
  await expect(customer.getByRole('alert').filter({ hasText: 'This link has already been used.' })).toBeVisible();
  await expect(customer.getByRole('button', { name: 'Approve' })).toHaveCount(0);
  await shoot(customer, 'refused-used-link');

  await customer.goto(await customerLink('order-503'));
  await customer.getByLabel('Most per payment').fill('5');
  await customer.getByLabel('Most per day').fill('5');

  await developer.goto(`/me/developer/apps/${appId}`);
  await developer.getByText('Edit details').click();
  await developer.getByLabel('What the app does').fill('Takes payments at both corner shops.');
  await developer.getByRole('button', { name: 'Save draft' }).click();
  // The confirmation must survive the page picking up the new draft.
  await expect(developer.getByText('Approved, draft in progress', { exact: true })).toBeVisible();
  await expect(developer.getByText('Draft saved.', { exact: false })).toBeVisible();
  await submitForReview(developer);
  await reviewer.goto(`/admin/apps/${appId}`);
  await reviewer.getByRole('button', { name: 'Approve', exact: true }).click();
  await expect(reviewer.getByRole('heading', { name: 'Approved version' })).toBeVisible();

  await customer.getByRole('button', { name: 'Approve' }).click();
  await expect(customer.getByRole('alert').filter({ hasText: 'This app changed while the page was open.' })).toBeVisible();
  await shoot(customer, 'refused-version-changed');
  expect(await grants()).toBe(made);
  // The link survives, and the reloaded page shows the new version.
  await customer.reload();
  await expect(customer.getByText('Takes payments at both corner shops.')).toBeVisible();
  await expect(customer.getByText('order-503')).toBeVisible();
  await expect(customer.getByRole('button', { name: 'Approve' })).toBeVisible();
});

test('a suspended app is refused, on the page and over HTTP', async () => {
  const { customer, developer, reviewer } = pages;
  await reviewer.goto(`/admin/apps/${appId}`);
  await reviewer.getByLabel('Reason for suspending').fill('Checking a complaint.');
  await reviewer.getByRole('button', { name: 'Suspend app' }).click();
  await expect(reviewer.getByRole('button', { name: 'Resume app' })).toBeVisible();

  await customer.goto(`/connect/${appId}`);
  await expect(customer.getByRole('alert').filter({ hasText: 'This app is suspended and cannot be connected.' })).toBeVisible();
  await expect(customer.getByRole('button', { name: 'Approve' })).toHaveCount(0);
  await checkPage(customer);
  await shoot(customer, 'refused-suspended');
  await developer.goto(`/me/developer/apps/${appId}`);
  await expect(developer.getByRole('alert').filter({ hasText: 'Staff suspended this app: Checking a complaint.' })).toBeVisible();
  const refused = await api.post('/api/v1/app/links', { headers: asApp(), data: { customerRef: 'order-504' } });
  expect(refused.status()).toBe(403);
  expect((await refused.json()).error).toBe('APP_SUSPENDED');

  await reviewer.getByLabel('Reason for resuming').fill('Complaint settled.');
  await reviewer.getByRole('button', { name: 'Resume app' }).click();
  await expect(reviewer.getByRole('button', { name: 'Suspend app' })).toBeVisible();
  await customer.goto(`/connect/${appId}`);
  await expect(customer.getByRole('button', { name: 'Approve' })).toBeVisible();
  await shoot(customer, 'approval-reusable-link');
});

test('the approval page refuses a bad, expired or lost link, a paused app and a player with no account', async () => {
  const page = pages.customer;
  const refused = async (message: string, image: string) => {
    await expect(page.getByRole('alert').filter({ hasText: message })).toBeVisible();
    await expect(page.getByRole('button', { name: 'Approve' })).toHaveCount(0);
    await expectNoSidewaysScroll(page);
    await shoot(page, image);
  };

  await page.goto(`/connect/${appId}?link=not-a-link-anyone-made`);
  await refused('This link is not valid.', 'refused-invalid-link');

  const expired = await customerLink('order-505');
  await db.execute(`UPDATE developer_app_link SET expires_at = CURRENT_TIMESTAMP(3) - INTERVAL 1 DAY
    WHERE customer_ref = 'order-505'`);
  await page.goto(expired);
  await refused('This link has expired.', 'refused-expired-link');

  await contexts.customer.clearCookies({ name: `app_link_${appId}` });
  await page.goto(`/connect/${appId}?customer=1`);
  await refused('Your link was lost.', 'refused-lost-link');

  // The developer's link to Explorer goes away: the app pauses until it is back.
  const developer = bin(players.developer.uuid);
  const [identity] = await rows(db, 'SELECT keycloak_sub FROM explorer_identity WHERE player_uuid_bin = ?', [developer]);
  await db.execute('DELETE FROM explorer_identity WHERE player_uuid_bin = ?', [developer]);
  try {
    await page.goto(`/connect/${appId}`);
    await refused('This app is paused and cannot be connected.', 'refused-paused');
  } finally {
    await db.execute('INSERT INTO explorer_identity (keycloak_sub, player_uuid_bin, minecraft_name) VALUES (?, ?, ?)',
      [identity!.keycloak_sub, developer, players.developer.name]);
  }

  await db.execute('UPDATE accounts SET is_archived = 1 WHERE account_id = ?', [players.customer.account]);
  try {
    await page.goto(`/connect/${appId}`);
    await refused('You have no account that can be connected.', 'refused-no-account');
  } finally {
    await db.execute('UPDATE accounts SET is_archived = 0 WHERE account_id = ?', [players.customer.account]);
  }
});

test('turning the flag on opens the feature, keys included, and off closes it again', async () => {
  const page = pages.ordinary;
  const me = async (token: string) => api.get('/api/v1/auth/me', {
    headers: { authorization: `Bearer ${token}`, [GATEWAY]: ADDRESS.ordinary },
  });
  const issueButton = page.getByRole('button', { name: 'Issue key', exact: true });

  await flag('treasury.developer_apps', true);
  await expect(async () => {
    await page.goto('/me/developer');
    await expect(issueButton).toBeVisible({ timeout: 1_000 });
  }).toPass({ timeout: 45_000 });
  await expect(page.getByRole('link', { name: 'Your apps' })).toBeVisible();
  await expect(page.getByRole('link', { name: 'Connected apps' }).first()).toBeVisible();
  await page.goto('/me/apps');
  await expect(page.getByRole('heading', { name: 'Connected apps', level: 1 })).toBeVisible();
  await page.goto(`/connect/${appId}`);
  await expect(page.getByRole('button', { name: 'Approve' })).toBeVisible();

  // Explorer and the REST API each refresh the flag on their own clock, so the
  // first issue may still be refused.
  await page.goto('/me/developer');
  await expect(async () => {
    await page.getByLabel('Name (optional)').fill('Till script');
    await issueButton.click();
    await expect(page.getByRole('status').filter({ hasText: 'Your new API key' })).toBeVisible({ timeout: 3_000 });
  }).toPass({ timeout: 45_000 });
  const first = await shownOnce(page, 'Your new API key');
  const issued = await me(first);
  expect(issued.status()).toBe(200);
  const { keyId, ownerUuid, keyType, accountId } = await issued.json();
  expect({ ownerUuid, keyType, accountId }).toEqual({
    ownerUuid: players.ordinary.uuid, keyType: 'PERSONAL', accountId: players.ordinary.account,
  });
  await page.reload();
  expect(await page.content()).not.toContain(first);

  const row = page.getByRole('region', { name: 'Your API keys' }).locator('tbody tr').filter({ hasText: `#${keyId}` });
  await expect(row).toContainText('Till script');
  await page.getByRole('button', { name: `Rename key ${keyId}` }).click();
  await page.getByLabel(`Name for key ${keyId}`).fill('Stall script');
  await page.getByRole('button', { name: 'Save', exact: true }).click();
  await expect(row).toContainText('Stall script');
  await checkPage(page);

  await page.getByRole('button', { name: `Reissue key ${keyId}` }).click();
  const second = await shownOnce(page, `New token for key #${keyId}`);
  expect(second).not.toBe(first);
  expect((await me(first)).status()).toBe(401);
  expect((await me(second)).status()).toBe(200);

  await page.getByRole('button', { name: `Revoke key ${keyId}` }).click();
  await expect(row.getByText('Revoked', { exact: true })).toBeVisible();
  expect((await me(second)).status()).toBe(401);
  const [key] = await rows(db, 'SELECT revoked, label FROM api_keys WHERE key_id = ?', [keyId]);
  expect(key).toEqual({ revoked: 1, label: 'Stall script' });

  await flag('treasury.developer_apps', false);
  await expect(async () => {
    await page.goto('/me/developer');
    await expect(page.getByRole('heading', { name: 'Webhooks and API', level: 1 })).toBeVisible();
    await expect(issueButton).toHaveCount(0, { timeout: 1_000 });
  }).toPass({ timeout: 45_000 });
  for (const path of ['/me/developer/apps', '/me/apps', `/connect/${appId}`]) await notFound(page, path);
  // The preview holders keep it.
  await pages.developer.goto(`/me/developer/apps/${appId}`);
  await expect(pages.developer.getByRole('heading', { name: APP.name, level: 1 })).toBeVisible();
});
