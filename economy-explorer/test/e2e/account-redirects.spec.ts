import { seedLink } from './seed-link';
import { test as base, expect, type BrowserContext, type Locator, type Page } from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';
import { encode } from 'next-auth/jwt';
import { randomUUID } from 'node:crypto';
import mysql, { type Connection, type ResultSetHeader, type RowDataPacket } from 'mysql2/promise';
import { testDbOptions } from '../integration/db';
import { visit } from './helpers';

// Admin → Account redirects, with signed sessions and live role resolution.
// Each test owns its accounts, players and redirects, under names no other spec
// uses, so both projects can run it at once.
//
// The first test needs only the app. The second changes redirects, which the
// explorer does through treasury-rest-api: it needs that service on this same
// disposable database and a SERVICE key (ADMIN_STACK_REST_E2E).

const secret = process.env.E2E_AUTH_SECRET;
const baseURL = process.env.E2E_BASE_URL ?? 'http://127.0.0.1:3100';
const PATH = '/admin/account-redirects';
const bin = (uuid: string) => Buffer.from(uuid.replaceAll('-', ''), 'hex');

async function signIn(context: BrowserContext, uuid: string) {
  const name = baseURL.startsWith('https:') ? '__Secure-authjs.session-token' : 'authjs.session-token';
  await seedLink(`redirects-${uuid}`, uuid, 'RedirectTester');
  const value = await encode({ secret: secret!, salt: name, token: { identityVersion: 1, sub: `redirects-${uuid}`, minecraftUuid: uuid, minecraftName: 'RedirectTester' } });
  await context.clearCookies();
  await context.addCookies([{ name, value, url: baseURL, httpOnly: true, sameSite: 'Lax', secure: baseURL.startsWith('https:') }]);
}

interface Fixture {
  conn: Connection;
  suffix: string;
  /** Holds the seeded admin role, which V67 gives both redirect permissions. */
  admin: string;
  /** Holds account_redirects.read and nothing else. */
  reader: string;
  /** Holds another admin permission (audit.read) and neither redirect permission. */
  auditor: string;
  /** Signed in, with no role beyond the player baseline. */
  outsider: string;
  /** An active government account and a player with the same name: a clash with no redirect. */
  clash: { name: string; accountId: number; player: string; walletId: number };
  /** Another active government account. */
  other: { name: string; accountId: number };
  /** A UUID that never joined, redirected to `other`. */
  legacy: { player: string; note: string };
  stored(player: string): Promise<{ account_id: number; note: string | null } | null>;
}

const test = base.extend<{ fx: Fixture }>({
  fx: async ({}, use) => {
    if (!/test/i.test(process.env.DB_NAME ?? '')) throw new Error('Account redirect E2E requires a disposable DB_NAME containing test.');
    const conn = await mysql.createConnection(testDbOptions());
    const suffix = randomUUID().slice(0, 8);
    const roles = { reader: `redirects_${suffix}`, auditor: `auditor_${suffix}` };
    const [admin, reader, auditor, outsider, clashPlayer, legacyPlayer] = [randomUUID(), randomUUID(), randomUUID(), randomUUID(), randomUUID(), randomUUID()];
    const owner = bin(randomUUID());
    const account = async (type: string, ownerBin: Buffer, name: string) =>
      (await conn.query<ResultSetHeader>('INSERT INTO accounts (account_type, owner_uuid_bin, display_name) VALUES (?, ?, ?)', [type, ownerBin, name]))[0].insertId;
    const accounts: number[] = [];
    try {
      const clash = { name: `Gov${suffix}`, accountId: 0, player: clashPlayer, walletId: 0 };
      const other = { name: `Dept${suffix}`, accountId: 0 };
      accounts.push(clash.accountId = await account('GOVERNMENT', owner, clash.name));
      accounts.push(other.accountId = await account('GOVERNMENT', owner, other.name));
      accounts.push(clash.walletId = await account('PERSONAL', bin(clashPlayer), clashPlayer));
      await conn.query('INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (?, ?)', [bin(clashPlayer), clash.name]);
      const legacy = { player: legacyPlayer, note: `Legacy ledger ${suffix}` };
      await conn.query('INSERT INTO account_redirects (redirect_uuid_bin, account_id, note) VALUES (?, ?, ?)', [bin(legacyPlayer), other.accountId, legacy.note]);
      await conn.query('INSERT INTO explorer_role (player_uuid_bin, role) VALUES (?, ?)', [bin(admin), 'admin']);
      for (const [key, permission, holder] of [[roles.reader, 'account_redirects.read', reader], [roles.auditor, 'audit.read', auditor]] as const) {
        await conn.query('INSERT INTO explorer_role_definition (role_key, name) VALUES (?, ?)', [key, key]);
        await conn.query('INSERT INTO explorer_role_permission (role_key, permission) VALUES (?, ?)', [key, permission]);
        await conn.query('INSERT INTO explorer_role (player_uuid_bin, role) VALUES (?, ?)', [bin(holder), key]);
      }
      await use({
        conn, suffix, admin, reader, auditor, outsider, clash, other, legacy,
        stored: async (player) => {
          const [rows] = await conn.query<RowDataPacket[]>('SELECT account_id, note FROM account_redirects WHERE redirect_uuid_bin = ?', [bin(player)]);
          return rows[0] ? { account_id: Number(rows[0].account_id), note: rows[0].note } : null;
        },
      });
    } finally {
      // Deleting an account removes the redirects that point at it (ON DELETE CASCADE).
      if (accounts.length) await conn.query('DELETE FROM accounts WHERE account_id IN (?)', [accounts]);
      await conn.query('DELETE FROM economy_players WHERE player_uuid_bin = ?', [bin(clashPlayer)]);
      await conn.query('DELETE FROM explorer_role_definition WHERE role_key IN (?)', [Object.values(roles)]);
      for (const uuid of [admin, reader, auditor, outsider]) {
        await conn.query('DELETE FROM explorer_role WHERE player_uuid_bin = ?', [bin(uuid)]);
        await conn.query('DELETE FROM explorer_identity WHERE player_uuid_bin = ?', [bin(uuid)]);
      }
      await conn.end();
    }
  },
});
test.beforeEach(async ({ context }) => { await context.clearCookies(); });
test.skip(!secret, 'Set E2E_AUTH_SECRET to the local test app AUTH_SECRET; managed Playwright runs configure it automatically.');

const clashTable = (page: Page) => page.getByRole('table', { name: 'Name clashes without a redirect' });
const redirectTable = (page: Page) => page.getByRole('table', { name: 'Account redirects' });
/**
 * A row's own cell for a column. On phones every column but the first folds into a
 * details block under it and its cell is hidden, so read these by content, not by role.
 */
const cell = (table: Locator, player: string, column: string) =>
  table.getByRole('row').filter({ hasText: player }).locator(`td[data-col="${column}"]`);
/** Nothing is cut off at the side of the screen: a phone must not have to scroll a table sideways to reach it. */
async function expectWithinScreenWidth(page: Page, ...parts: Locator[]) {
  const width = page.viewportSize()!.width;
  for (const part of parts) {
    const box = (await part.boundingBox())!;
    expect(box.x).toBeGreaterThanOrEqual(0);
    expect(box.x + box.width).toBeLessThanOrEqual(width);
  }
}
const changeButtons = (page: Page) => page.getByRole('button', { name: /^(New redirect|Add redirect|Edit redirect|Remove redirect)/ });
/** On phones each row's folded columns open under it. Wider screens have nothing to open. */
async function openRowDetails(page: Page) {
  for (const summary of await page.locator('details.dt-more > summary').filter({ visible: true }).all()) await summary.click();
}

async function expectNoSeriousAxeViolations(page: Page) {
  const results = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa', 'best-practice']).analyze();
  const blocking = results.violations
    .filter((v) => v.impact === 'serious' || v.impact === 'critical')
    .map((v) => `${v.impact} ${v.id}: ${v.help} — ${v.nodes.map((n) => n.target.join(' ')).slice(0, 5).join(' | ')}`);
  expect(blocking).toEqual([]);
}

test('redirects and name clashes are listed for readers, with balances and controls only for those allowed them', async ({ page, context, fx }) => {
  const errors: string[] = [];
  page.on('pageerror', (error) => errors.push(error.message));

  // No admin permission at all: the admin area is closed and none of the data is sent.
  await signIn(context, fx.outsider);
  await visit(page, PATH);
  await expect(page.getByText('Administrative permission required', { exact: true })).toBeVisible();
  await expect(page.locator('body')).not.toContainText(fx.clash.name);
  await expect(page.locator('body')).not.toContainText(fx.legacy.player);

  // Another admin permission: the page names the one it needs, sends none of the data, and is not in the navigation.
  await signIn(context, fx.auditor);
  await visit(page, PATH);
  await expect(page.getByText('Account redirect access required', { exact: true })).toBeVisible();
  await expect(page.locator('main')).toContainText('account_redirects.read');
  await expect(page.locator(`a[href="${PATH}"]`)).toHaveCount(0);
  await expect(page.locator('body')).not.toContainText(fx.clash.name);
  await expect(page.locator('body')).not.toContainText(fx.legacy.player);

  // account_redirects.read: both tables, wallet numbers without balances, nothing to change.
  await signIn(context, fx.reader);
  await visit(page, PATH);
  await expect(page.getByRole('heading', { level: 1, name: 'Account redirects', exact: true })).toBeVisible();
  await expect(cell(clashTable(page), fx.clash.player, 'player')).toContainText(fx.clash.name);
  await expect(cell(clashTable(page), fx.clash.player, 'account').locator('a')).toHaveAttribute('href', `/accounts/${fx.clash.accountId}`);
  await expect(cell(clashTable(page), fx.clash.player, 'wallet')).toHaveText(`#${fx.clash.walletId}`);
  await expect(cell(redirectTable(page), fx.legacy.player, 'player')).toContainText('No name on record');
  await expect(cell(redirectTable(page), fx.legacy.player, 'account')).toContainText(fx.other.name);
  await expect(cell(redirectTable(page), fx.legacy.player, 'account').locator('a')).toHaveAttribute('href', `/accounts/${fx.other.accountId}`);
  await expect(cell(redirectTable(page), fx.legacy.player, 'wallet')).toHaveText('None');
  await expect(cell(redirectTable(page), fx.legacy.player, 'note')).toHaveText(fx.legacy.note);
  await expect(changeButtons(page)).toHaveCount(0);
  await expect(page.getByText('Treasury admin API is not configured')).toHaveCount(0);
  // Neither table is cut off at the side of the screen, also with each row's details open.
  await expectWithinScreenWidth(page, clashTable(page), redirectTable(page));
  await openRowDetails(page);
  await expectWithinScreenWidth(page, clashTable(page), redirectTable(page));

  // The admin role: balances too, and the tool is in the admin navigation.
  await signIn(context, fx.admin);
  await visit(page, PATH);
  await expect(cell(clashTable(page), fx.clash.player, 'wallet')).toHaveText(new RegExp(`^#${fx.clash.walletId} · \\D*0\\.00$`));
  await expect(page.locator(`a[href="${PATH}"][aria-current="page"]`)).not.toHaveCount(0);
  if (process.env.ADMIN_STACK_REST_E2E) {
    await expect(page.getByRole('button', { name: 'New redirect', exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: `Add redirect for ${fx.clash.name}`, exact: true })).toBeVisible();
    // The buttons that change a redirect are on screen without scrolling a table sideways, also beside open details.
    await expectWithinScreenWidth(page, clashTable(page), redirectTable(page), ...await changeButtons(page).all());
    await openRowDetails(page);
    await expectWithinScreenWidth(page, clashTable(page), redirectTable(page), ...await changeButtons(page).all());
  } else {
    // Without the Treasury admin API the page says so and offers no changes.
    await expect(page.getByRole('alert').filter({ hasText: 'Treasury admin API is not configured' })).toBeVisible();
    await expect(changeButtons(page)).toHaveCount(0);
  }
  await expectNoSeriousAxeViolations(page);
  expect(errors).toEqual([]);
});

test('an operator adds, retargets and removes a redirect through the real API', async ({ page, context, fx }) => {
  test.skip(!process.env.ADMIN_STACK_REST_E2E, 'requires local REST on this disposable database');
  test.setTimeout(90_000);
  const errors: string[] = [];
  page.on('pageerror', (error) => errors.push(error.message));
  const { clash, other } = fx;
  const clashLabel = `${clash.name} (#${clash.accountId})`;
  const otherLabel = `${other.name} (#${other.accountId})`;
  const note = `e2e ${fx.suffix}`;
  await signIn(context, fx.admin);
  await visit(page, PATH);

  // Add from the name clash list: the account with the player's name is preselected.
  await page.getByRole('button', { name: `Add redirect for ${clash.name}`, exact: true }).click();
  const add = page.getByRole('dialog', { name: `Add redirect for ${clash.name}` });
  await expect(add.getByLabel('Government account', { exact: true })).toHaveValue(String(clash.accountId));
  await add.getByLabel('Note', { exact: true }).fill(`  ${note}  `);
  await expectNoSeriousAxeViolations(page);
  await add.getByRole('button', { name: 'Review', exact: true }).click();
  // Focus goes to the review, not to the button that confirms it.
  await expect(add.getByRole('group', { name: 'Review' })).toBeFocused();
  await expect(add).toContainText(`will be able to spend from ${clashLabel} through any plugin that pays with Vault`);
  await expect(add).toContainText(`Vault stops using their personal wallet #${clash.walletId}, which holds`);
  await expect(add).toContainText(clash.player);
  await expectNoSeriousAxeViolations(page);
  await add.getByRole('button', { name: 'Create redirect', exact: true }).click();
  await expect(add).toBeHidden();
  await expect(cell(redirectTable(page), clash.player, 'account')).toContainText(clash.name);
  await expect(cell(redirectTable(page), clash.player, 'note')).toHaveText(note);
  await expect(clashTable(page).getByRole('row').filter({ hasText: clash.player })).toHaveCount(0);
  expect(await fx.stored(clash.player)).toEqual({ account_id: clash.accountId, note });

  // A second redirect for the same player is refused before anything is saved.
  await page.getByRole('button', { name: 'New redirect', exact: true }).click();
  const fresh = page.getByRole('dialog', { name: 'New redirect' });
  await fresh.getByLabel('Player name or UUID', { exact: true }).fill(clash.name.toUpperCase());
  await fresh.getByLabel('Government account', { exact: true }).selectOption(String(other.accountId));
  await fresh.getByRole('button', { name: 'Review', exact: true }).click();
  await expect(fresh.getByRole('alert')).toHaveText(`${clash.name} already has a redirect to account #${clash.accountId}. Change it in the table instead.`);
  // The browser dropped focus when the pressed button was disabled; it is back on the button.
  await expect(fresh.getByRole('button', { name: 'Review', exact: true })).toBeFocused();
  await fresh.getByRole('button', { name: 'Cancel', exact: true }).click();
  await expect(fresh).toBeHidden();

  // Retarget it.
  await page.getByRole('button', { name: `Edit redirect for ${clash.name}`, exact: true }).click();
  const edit = page.getByRole('dialog', { name: `Edit redirect for ${clash.name}` });
  await expect(edit.getByLabel('Note', { exact: true })).toHaveValue(note);
  await expect(edit.getByRole('button', { name: 'Review', exact: true })).toBeDisabled();
  await edit.getByLabel('Government account', { exact: true }).selectOption(String(other.accountId));
  await edit.getByRole('button', { name: 'Review', exact: true }).click();
  await expect(edit).toContainText('Pays into now');
  await expect(edit).toContainText(`will be able to spend from ${otherLabel}`);
  await edit.getByRole('button', { name: 'Save changes', exact: true }).click();
  await expect(edit).toBeHidden();
  await expect(cell(redirectTable(page), clash.player, 'account')).toContainText(other.name);
  expect(await fx.stored(clash.player)).toEqual({ account_id: other.accountId, note });

  // A change made elsewhere while the dialog is open is noticed, and nothing is overwritten.
  await page.getByRole('button', { name: `Edit redirect for ${clash.name}`, exact: true }).click();
  await fx.conn.query('UPDATE account_redirects SET account_id = ? WHERE redirect_uuid_bin = ?', [clash.accountId, bin(clash.player)]);
  await edit.getByLabel('Note', { exact: true }).fill('overwrites a change it never saw');
  await edit.getByRole('button', { name: 'Review', exact: true }).click();
  await expect(edit.getByRole('alert')).toHaveText('This redirect changed since you opened the page. Refresh before changing it.');
  await edit.getByRole('button', { name: 'Cancel', exact: true }).click();
  expect(await fx.stored(clash.player)).toEqual({ account_id: clash.accountId, note });
  await visit(page, PATH);
  await expect(cell(redirectTable(page), clash.player, 'account')).toContainText(clash.name);

  // Remove it: the confirmation says the name clash comes back.
  await page.getByRole('button', { name: `Remove redirect for ${clash.name}`, exact: true }).click();
  const remove = page.getByRole('dialog', { name: `Remove redirect for ${clash.name}?` });
  await expect(remove).toContainText(`Vault stops sending this Minecraft account’s payments to ${clashLabel}.`);
  await expect(remove).toContainText(`${clash.name} is also the name of an active government account. Without a redirect, Treasury refuses this player’s Vault payments`);
  await expectNoSeriousAxeViolations(page);
  await remove.getByRole('button', { name: 'Remove redirect', exact: true }).click();
  await expect(remove).toBeHidden();
  await expect(redirectTable(page).getByRole('row').filter({ hasText: clash.player })).toHaveCount(0);
  await expect(cell(clashTable(page), clash.player, 'player')).toContainText(clash.name);
  expect(await fx.stored(clash.player)).toBeNull();

  // A UUID that never joined can be redirected, after a warning.
  const stranger = randomUUID();
  await page.getByRole('button', { name: 'New redirect', exact: true }).click();
  await fresh.getByLabel('Player name or UUID', { exact: true }).fill(stranger.replaceAll('-', '').toUpperCase());
  await fresh.getByLabel('Government account', { exact: true }).selectOption(String(other.accountId));
  await fresh.getByRole('button', { name: 'Review', exact: true }).click();
  await expect(fresh).toContainText('Never seen');
  await expect(fresh).toContainText(stranger);
  await fresh.getByRole('button', { name: 'Create redirect', exact: true }).click();
  await expect(fresh).toBeHidden();
  await expect(cell(redirectTable(page), stranger, 'account')).toContainText(other.name);
  expect(await fx.stored(stranger)).toEqual({ account_id: other.accountId, note: null });

  // Each change is in the audit log with the redirect before and after it.
  const [audit] = await fx.conn.query<RowDataPacket[]>(
    "SELECT action, target_type, bin_to_uuid(actor_uuid_bin) AS actor, before_json, after_json FROM explorer_audit WHERE target_id = ? AND action LIKE 'account\\_redirect.%' ORDER BY audit_id",
    [clash.player],
  );
  expect(audit.map((row) => ({ action: row.action, type: row.target_type, actor: String(row.actor).toLowerCase(), before: JSON.parse(row.before_json ?? 'null'), after: JSON.parse(row.after_json ?? 'null') }))).toEqual([
    { action: 'account_redirect.create', type: 'account_redirect', actor: fx.admin, before: null, after: { accountId: clash.accountId, note } },
    { action: 'account_redirect.update', type: 'account_redirect', actor: fx.admin, before: { accountId: clash.accountId, note }, after: { accountId: other.accountId, note } },
    { action: 'account_redirect.delete', type: 'account_redirect', actor: fx.admin, before: { accountId: clash.accountId, note }, after: null },
  ]);
  expect(errors).toEqual([]);
});
