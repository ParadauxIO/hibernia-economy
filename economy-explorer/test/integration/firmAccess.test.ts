import { beforeAll, describe, expect, it, vi } from 'vitest';
import mysql from 'mysql2/promise';
import { sql } from 'kysely';

vi.hoisted(() => {
  process.env.DB_NAME = `${process.env.DB_NAME ?? 'economy_test'}_access`;
});

import { ALICE, BOB, DAVE, HAS_DB, resetDb, resetDbThroughVersion, testDbOptions } from './db';
import { db, uuidToBin } from '@/lib/db';
import { hasFirmFinancialAccess } from '@/lib/sql/firm';
import { canReadAccount } from '@/lib/sql/ledger';
import { accessSnapshot, hasFirmAction } from '@/lib/sql/firmAccess';

describe.runIf(HAS_DB)('Explorer reads the shared firm policy after each committed change', () => {
  beforeAll(async () => {
    const { database, ...server } = testDbOptions();
    const admin = await mysql.createConnection(server);
    try { await admin.query(`CREATE DATABASE IF NOT EXISTS \`${database}\``); }
    finally { await admin.end(); }
  });

  it('keeps financial access and hides the editor before the server migrates', async () => {
    await resetDbThroughVersion(60);
    expect(await hasFirmAction(1, BOB, 'webhook.manage')).toBe(true);
    expect(await hasFirmAction(1, ALICE, 'roles.manage')).toBe(false);
    expect(await accessSnapshot(1, ALICE)).toBeNull();
  });

  it('keeps editing paused during enforcement checks', async () => {
    await resetDb();
    await sql`UPDATE feature_flags SET enabled=1 WHERE name='business.permissions.enabled'`.execute(db);
    expect((await accessSnapshot(1, ALICE))?.canEdit).toBe(false);
    await expect(save(ALICE, 'roles.manage', 0)).rejects.toThrow(/paused/);
  });

  // MariaDB compares an INT column with text by the number the text starts with.
  it('answers only for a real firm id, in both rollout modes', async () => {
    const notFirmOne = ['1', '1 ', '1x', '1/../2', '1#', true, [1], null, undefined];
    await resetDbThroughVersion(60);
    expect(await hasFirmAction(1, BOB, 'webhook.manage')).toBe(true);
    for (const id of notFirmOne) expect(await hasFirmAction(id as never, BOB, 'webhook.manage'), JSON.stringify(id)).toBe(false);

    await resetDb();
    await sql`UPDATE feature_flags SET enabled=1 WHERE name IN ('business.permissions.enabled','business.role_edits')`.execute(db);
    expect(await hasFirmAction(1, ALICE, 'roles.manage')).toBe(true);
    for (const id of notFirmOne) expect(await hasFirmAction(id as never, ALICE, 'roles.manage'), JSON.stringify(id)).toBe(false);
  });

  function save(actor: string, actions: string, revision: number) {
    return db.transaction().setIsolationLevel('read committed').execute(tx => sql`
      CALL change_firm_role(1,${uuidToBin(actor)},'SAVE','Finance','Finance',1,${actions},${revision})
    `.execute(tx));
  }

  it('updates the same employee immediately after delegation, self-edit and revocation', async () => {
    await resetDb();
    await sql`UPDATE feature_flags SET enabled=1 WHERE name IN ('business.permissions.enabled','business.role_edits')`.execute(db);
    expect(await accessSnapshot(1, DAVE)).toBeNull();
    expect((await accessSnapshot(1, ALICE))?.canEdit).toBe(true);
    expect((await accessSnapshot(1, BOB))?.canEdit).toBe(false);
    await save(ALICE, 'roles.manage,finance.read', 0);
    const delegated = await accessSnapshot(1, BOB);
    expect(delegated?.canEdit).toBe(true);
    expect(await hasFirmFinancialAccess(1, BOB)).toBe(true);
    expect(await hasFirmAction(1, BOB, 'money.spend')).toBe(false);
    await save(BOB, 'roles.manage,money.authorize', delegated!.revision);
    expect(await hasFirmAction(1, BOB, 'finance.read')).toBe(true);
    expect(await hasFirmAction(1, BOB, 'money.spend')).toBe(true);
    await expect(save(ALICE, '', delegated!.revision)).rejects.toThrow(/Reload/);
    await save(ALICE, 'chestshop.stock', (await accessSnapshot(1, ALICE))!.revision);
    expect(await hasFirmAction(1, BOB, 'chestshop.stock')).toBe(true);
    expect(await hasFirmAction(1, BOB, 'money.spend')).toBe(false);
    expect(await hasFirmFinancialAccess(1, BOB)).toBe(false);
    expect(await accessSnapshot(1, BOB)).toMatchObject({ canEdit: false, history: [] });
    await expect(save(BOB, 'roles.manage', 0)).rejects.toThrow(/permission required/);

    const latest = (await accessSnapshot(1, ALICE))!;
    const edits = await Promise.allSettled([
      save(ALICE, 'staff.assign', latest.revision),
      save(ALICE, 'sales.read', latest.revision),
    ]);
    expect(edits.filter(result => result.status === 'fulfilled')).toHaveLength(1);
    const conflict = edits.find(result => result.status === 'rejected');
    expect(conflict?.reason.message).toMatch(/Reload/);
    const current = (await accessSnapshot(1, ALICE))!;
    expect(current.history).toHaveLength(latest.history.length + 1);
    expect(current.roles.find(role => role.name === 'Finance')?.grants)
      .toBe(edits[0].status === 'fulfilled' ? 'staff.assign' : 'sales.read');
  });

  it('refuses the role editor while role edits are paused, even to the proprietor', async () => {
    await resetDb();
    await sql`UPDATE feature_flags SET enabled=1 WHERE name='business.permissions.enabled'`.execute(db);
    await sql`UPDATE feature_flags SET enabled=0 WHERE name='business.role_edits'`.execute(db);
    expect(await hasFirmAction(1, ALICE, 'roles.manage')).toBe(false);
    // Only editing is paused: the proprietor keeps every other action.
    expect(await hasFirmAction(1, ALICE, 'webhook.manage')).toBe(true);
    await sql`UPDATE feature_flags SET enabled=1 WHERE name='business.role_edits'`.execute(db);
    expect(await hasFirmAction(1, ALICE, 'roles.manage')).toBe(true);
  });

  describe.each([
    ['before the server migrates', async () => { await resetDbThroughVersion(60); }],
    ['with firm permissions enforced', async () => {
      await resetDb();
      await sql`UPDATE feature_flags SET enabled=1 WHERE name IN ('business.permissions.enabled','business.role_edits')`.execute(db);
    }],
  ])('a former employee, %s', (_mode, setup) => {
    it('loses every firm access check once the employee row has left_at set', async () => {
      await setup();
      expect(await hasFirmFinancialAccess(1, BOB)).toBe(true);
      expect(await hasFirmAction(1, BOB, 'webhook.manage')).toBe(true);
      await sql`UPDATE firm_employee SET left_at = NOW(), removed_by_uuid_bin = ${uuidToBin(ALICE)} WHERE firm_id = 1 AND player_uuid_bin = ${uuidToBin(BOB)}`.execute(db);

      expect(await hasFirmFinancialAccess(1, BOB)).toBe(false);
      expect(await hasFirmAction(1, BOB, 'webhook.manage')).toBe(false);
      expect(await accessSnapshot(1, BOB)).toBeNull();
    });
  });

  it('a former employee can no longer read the firm’s account through the firm relationship', async () => {
    await resetDb();
    expect(await canReadAccount(3, BOB)).toBe(true);
    await sql`UPDATE firm_employee SET left_at = NOW(), removed_by_uuid_bin = ${uuidToBin(ALICE)} WHERE firm_id = 1 AND player_uuid_bin = ${uuidToBin(BOB)}`.execute(db);
    expect(await canReadAccount(3, BOB)).toBe(false);
  });
});
