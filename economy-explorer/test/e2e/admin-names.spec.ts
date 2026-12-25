import { test, expect, type BrowserContext } from '@playwright/test';
import { randomUUID } from 'node:crypto';
import mysql from 'mysql2/promise';
import { visit } from './helpers';
import { testDbOptions } from '../integration/db';

// Admin → Names (PAR-501): the read-only name-clash list. Uses the role shim
// (E2E_TEST_AUTH=1); the shim's admin holds both permissions the page needs.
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
    await expect(page.getByText('Fixes cannot be applied from here yet.')).toBeVisible();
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
