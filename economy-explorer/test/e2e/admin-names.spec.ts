import { test, expect, type BrowserContext } from '@playwright/test';
import { randomUUID } from 'node:crypto';
import mysql from 'mysql2/promise';
import { visit } from './helpers';
import { testDbOptions } from '../integration/db';

// Admin → Names (PAR-501): the name-clash list and its fix controls. Uses the
// role shim (E2E_TEST_AUTH=1); the shim's admin holds the permissions the page
// needs. The managed app has no Treasury REST API configured, so the fix
// controls are covered here in their disabled state; the dry run, the apply and
// the REST calls are covered by the unit and integration tests, and applying for
// real needs the REST stack (ADMIN_STACK_REST_E2E, as admin-operator-workflows).
test.skip(!process.env.E2E_AUTH_SHIM, 'auth shim not enabled (set E2E_AUTH_SHIM=1 with a seeded test app)');

const baseURL = process.env.E2E_BASE_URL || 'http://127.0.0.1:3000';
const ALICE = '00000000-0000-0000-0000-00000000a1ce';

async function loginAs(context: BrowserContext, role: string) {
  await context.addCookies([{ name: 'e2e_viewer', value: role, url: baseURL }]);
}

test('an admin sees a clashing firm and player with the recommended rename', async ({ page, context }) => {
  if (!/test/i.test(process.env.DB_NAME ?? '')) throw new Error('Disposable test database required');
  const conn = await mysql.createConnection(testDbOptions());
  const suffix = randomUUID().slice(0, 8);
  const name = `Clash${suffix}`;
  const uuid = randomUUID();
  let firmId: number | undefined;
  try {
    await conn.query("INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (UNHEX(REPLACE(?, '-', '')), ?)", [uuid, name]);
    const [firm] = await conn.query<mysql.ResultSetHeader>("INSERT INTO firm (display_name, proprietor_uuid_bin) VALUES (?, UNHEX(REPLACE(?, '-', '')))", [name.toUpperCase(), ALICE]);
    firmId = firm.insertId;
    await loginAs(context, 'admin');

    await visit(page, `/admin/names?q=${name}`);
    await expect(page.getByRole('heading', { level: 1, name: 'Names' })).toBeVisible();
    await expect(page.getByText(/cannot be done here yet/)).toBeVisible();
    await expect(page.getByText('This page is read-only')).toHaveCount(0);
    const table = page.getByRole('table', { name: 'Name clashes' });
    await expect(table.getByRole('row')).toHaveCount(2);
    const row = table.getByRole('row').filter({ hasText: name.toUpperCase() });
    await expect(row.getByRole('link', { name: name.toUpperCase(), exact: true })).toHaveAttribute('href', `/admin/firms/${firmId}`);
    await expect(row.getByRole('link', { name, exact: true })).toHaveAttribute('href', `/admin/players/${uuid}`);
    await expect(row.getByText('Rename firm')).toBeVisible();
    await expect(row.getByText(`${name.toUpperCase()}-Firm`)).toBeVisible();

    // The summary counts link to the list filtered to that action.
    await page.getByRole('link', { name: 'Release name' }).click();
    await expect(page).toHaveURL(/f=action:in:release-name/);

    // Filtering to another action hides the row.
    await visit(page, `/admin/names?q=${name}&f=action:in:release-name`);
    await expect(page.getByText(/^No name clashes match/)).toBeVisible();
  } finally {
    if (firmId) await conn.query('DELETE FROM firm WHERE firm_id = ?', [firmId]);
    await conn.query("DELETE FROM economy_players WHERE player_uuid_bin = UNHEX(REPLACE(?, '-', ''))", [uuid]);
    await conn.end();
  }
});

test('a government account named after its owner links to the account redirects tool until the player is linked', async ({ page, context }) => {
  if (!/test/i.test(process.env.DB_NAME ?? '')) throw new Error('Disposable test database required');
  const conn = await mysql.createConnection(testDbOptions());
  const name = `Dept${randomUUID().slice(0, 8)}`;
  const uuid = randomUUID();
  let accountId: number | undefined;
  try {
    await conn.query("INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (UNHEX(REPLACE(?, '-', '')), ?)", [uuid, name]);
    const [account] = await conn.query<mysql.ResultSetHeader>(
      "INSERT INTO accounts (account_type, owner_uuid_bin, display_name) VALUES ('GOVERNMENT', UNHEX(REPLACE(?, '-', '')), ?)", [uuid, name]);
    accountId = account.insertId;
    await loginAs(context, 'admin');

    await visit(page, `/admin/names?q=${name}`);
    const table = page.getByRole('table', { name: 'Name clashes' });
    const row = table.getByRole('row').filter({ hasText: name });
    await expect(row.getByText('Link player to account')).toBeVisible();
    await expect(row.getByText(/Not linked yet/)).toBeVisible();
    await expect(row.getByRole('link', { name: 'Add a redirect' })).toHaveAttribute('href', '/admin/account-redirects');

    // Once the redirect exists there is nothing left to add from this row.
    await conn.query("INSERT INTO account_redirects (redirect_uuid_bin, account_id, note) VALUES (UNHEX(REPLACE(?, '-', '')), ?, 'e2e')", [uuid, accountId]);
    await visit(page, `/admin/names?q=${name}`);
    await expect(row.getByText(/Already linked/)).toBeVisible();
    await expect(row.getByRole('link', { name: 'Add a redirect' })).toHaveCount(0);
  } finally {
    await conn.query("DELETE FROM account_redirects WHERE redirect_uuid_bin = UNHEX(REPLACE(?, '-', ''))", [uuid]);
    if (accountId) await conn.query('DELETE FROM accounts WHERE account_id = ?', [accountId]);
    await conn.query("DELETE FROM economy_players WHERE player_uuid_bin = UNHEX(REPLACE(?, '-', ''))", [uuid]);
    await conn.end();
  }
});

test('with no Treasury API configured, every fix control is disabled and says why', async ({ page, context }) => {
  if (!/test/i.test(process.env.DB_NAME ?? '')) throw new Error('Disposable test database required');
  const conn = await mysql.createConnection(testDbOptions());
  const suffix = randomUUID().slice(0, 8);
  const active = `Fixa${suffix}`;
  const disbanded = `Fixb${suffix}`;
  const uuids = [randomUUID(), randomUUID()];
  const firmIds: number[] = [];
  try {
    for (const [i, name] of [active, disbanded].entries()) {
      await conn.query("INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (UNHEX(REPLACE(?, '-', '')), ?)", [uuids[i], name]);
      const [firm] = await conn.query<mysql.ResultSetHeader>(
        "INSERT INTO firm (display_name, proprietor_uuid_bin, is_archived) VALUES (?, UNHEX(REPLACE(?, '-', '')), ?)", [name, ALICE, i]);
      firmIds.push(firm.insertId);
    }
    await loginAs(context, 'admin');
    await visit(page, '/admin/names?q=' + suffix);

    const table = page.getByRole('table', { name: 'Name clashes' });
    await expect(table.getByRole('row')).toHaveCount(3);
    const rename = table.getByRole('button', { name: `Rename ${active}` });
    const release = table.getByRole('button', { name: `Release ${disbanded}` });
    await expect(rename).toBeDisabled();
    await expect(release).toBeDisabled();
    await expect(table.getByRole('row').filter({ hasText: active }).getByText(/Treasury admin API is not configured/)).toBeVisible();

    // The bulk controls act on the filtered list, and are disabled for the same reason.
    const fixAll = page.getByRole('region', { name: 'Fix the rows in this list' });
    await expect(fixAll.getByRole('button', { name: /^Rename 1 firm matching the current filters$/ })).toBeDisabled();
    await expect(fixAll.getByRole('button', { name: /^Release 1 name matching the current filters$/ })).toBeDisabled();
    await expect(fixAll.getByText(/Treasury admin API is not configured/).first()).toBeVisible();

    // Rows that cannot be fixed here get no control; filtering to them hides the bulk section.
    await visit(page, `/admin/names?q=${suffix}&f=action:in:review`);
    await expect(page.getByRole('region', { name: 'Fix the rows in this list' })).toHaveCount(0);
  } finally {
    for (const id of firmIds) await conn.query('DELETE FROM firm WHERE firm_id = ?', [id]);
    for (const uuid of uuids) await conn.query("DELETE FROM economy_players WHERE player_uuid_bin = UNHEX(REPLACE(?, '-', ''))", [uuid]);
    await conn.end();
  }
});

test('the page needs both firm and account admin permissions, even for other admin tools', async ({ page, context }) => {
  await loginAs(context, 'moderator');
  await visit(page, '/admin/names');
  await expect(page.getByText('Name administration access required')).toBeVisible();
  await expect(page.getByRole('navigation', { name: 'Admin' }).getByRole('link', { name: 'Names' })).toHaveCount(0);
  await expect(page.getByRole('table', { name: 'Name clashes' })).toHaveCount(0);

  await context.clearCookies();
  await loginAs(context, 'player');
  await visit(page, '/admin/names');
  await expect(page.locator('.access-gate')).toBeVisible();
  await expect(page.getByRole('table', { name: 'Name clashes' })).toHaveCount(0);
});
