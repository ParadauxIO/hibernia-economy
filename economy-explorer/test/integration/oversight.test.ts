import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { readFile } from 'node:fs/promises';
import mysql from 'mysql2/promise';
import { sql } from 'kysely';

vi.hoisted(() => { process.env.DB_NAME = `${process.env.DB_NAME ?? 'economy_test'}_oversight`; });
vi.mock('@/lib/featureFlags', () => ({ isFeatureEnabled: vi.fn(async () => true) }));
vi.mock('next/headers', () => ({ headers: async () => new Headers() }));
vi.mock('@/lib/redis', () => ({ redis: () => null, tenantKey: (key: string) => key }));

import { ALICE, BOB, CAROL, HAS_DB, resetDb, testDbOptions } from './db';
import { pendingDebits, outstandingFines } from '@/lib/sql/oversight';
import { db } from '@/lib/db';
import { isFeatureEnabled } from '@/lib/featureFlags';
import type { Viewer } from '@/lib/auth/viewer';
import { getDebits, getKey } from '@/lib/services/oversight';
import { permissionsFor } from '../role-fixtures';

function viewer(uuid: string, admin = false): Viewer {
  return { anon: false, keycloakSub: uuid, minecraftUuid: uuid, minecraftName: 'Test', linked: true,
    role: 'player', capabilities: ['player'], permissions: permissionsFor(admin ? 'admin' : 'player') };
}

describe.skipIf(!HAS_DB)('oversight on the migrated database', () => {
  beforeAll(async () => {
    const options = testDbOptions();
    delete options.database;
    const c = await mysql.createConnection({ ...options, multipleStatements: true });
    try {
      await c.query('CREATE DATABASE IF NOT EXISTS ??', [process.env.DB_NAME]);
      await resetDb();
      await c.query('USE ??', [process.env.DB_NAME]);
      await c.query(await readFile('test/integration/oversight-fixture.sql', 'utf8'));
    } finally { await c.end(); }
  }, 60000);
  afterAll(async () => { await db.destroy(); });

  it('scopes detail, search and collections to the payer or a current finance role', async () => {
    expect((await getDebits(viewer(ALICE), false, {id:'12'}))?.mandates[0]?.committed).toBe('22.34');
    expect((await getDebits(viewer(BOB), false, {id:'12'}))?.collections).toHaveLength(0);
    expect((await getDebits(viewer(BOB), false, {view:'firm',collection:'stale'}))?.collections).toHaveLength(1);
    expect((await getDebits(viewer(CAROL), false, {view:'firm',id:'12'}))?.mandates).toHaveLength(0);
    expect((await getDebits(viewer(CAROL), false, {q:'Club'}))?.mandates).toHaveLength(0);
    await expect(getDebits(viewer(ALICE), true, {})).rejects.toThrow();
    const admin = await getDebits(viewer(CAROL,true), true, {q:'#12'});
    expect(admin?.summary).toMatchObject({ active:1, stale:1, day:'12.34' });
    expect(admin?.mandates).toHaveLength(1);
  });

  it('scopes government spending and lifecycle data to the issuer or an authorized administrator', async () => {
    expect(await getKey(viewer(BOB), false, '17', 0)).toBeNull();
    await expect(getKey(viewer(BOB), true, '17', 0)).rejects.toThrow();
    const detail = await getKey(viewer(ALICE), false, '17', 0);
    expect(detail?.key).toMatchObject({ account_id:5, daily_limit:'100.00', today:'20.00', total:'20.00' });
    expect(detail?.events[0]?.event_type).toBe('Issued');
    expect(detail?.key).not.toHaveProperty('jwt_id');
    expect(detail?.key).not.toHaveProperty('token');
    await sql`UPDATE api_keys SET revoked=1 WHERE key_id=17`.execute(db);
    expect((await getKey(viewer(BOB,true), true, '17', 0))?.events[0]?.event_type).toBe('Revoked');
  });

  it('keeps pending government requests and notices private to the payer', async () => {
    await sql`INSERT INTO direct_debit_mandate
      (mandate_id,payee_account_id,payer_account_id,payer_uuid_bin,kind,period,cap,reference,
       proposed_by_uuid_bin,proposed_at,expires_at)
      SELECT 13,5,1,owner_uuid_bin,'ON_DEMAND','MONTHLY',100,'Transit',owner_uuid_bin,
        UTC_TIMESTAMP(),UTC_TIMESTAMP()+INTERVAL 1 DAY FROM accounts WHERE account_id=1`.execute(db);
    expect(await pendingDebits(ALICE)).toBe(1);
    expect(await pendingDebits(BOB)).toBe(0);
    expect((await getDebits(viewer(ALICE), false, {id:'13'}))?.mandates[0]?.firm).toContain('Government');
    expect((await getDebits(viewer(BOB), false, {id:'13',view:'firm'}))?.mandates).toHaveLength(0);
    await sql`UPDATE direct_debit_mandate SET expires_at=UTC_TIMESTAMP() WHERE mandate_id=13`.execute(db);
    expect(await pendingDebits(ALICE)).toBe(0);
    await sql`INSERT INTO government_fine_notice
      (gov_account_id,player_uuid_bin,amount,reason,issued_by_uuid_bin,issued_at,api_key_id,request_id)
      SELECT 5,owner_uuid_bin,10,'Parking',owner_uuid_bin,UTC_TIMESTAMP(),17,'fine1'
      FROM accounts WHERE account_id=1`.execute(db);
    expect(await outstandingFines(ALICE)).toMatchObject([{ reason:'Parking',amount:'10.00' }]);
    expect(await outstandingFines(BOB)).toEqual([]);
  });

  it('checks flags before touching the migrated tables', async () => {
    vi.mocked(isFeatureEnabled).mockResolvedValue(false);
    await sql`RENAME TABLE direct_debit_mandate TO old_mandate, government_key_policy TO old_policy`.execute(db);
    try {
      expect(await getDebits(viewer(ALICE), false, {})).toBeNull();
      expect(await getKey(viewer(ALICE), false, '17', 0)).toBeNull();
    } finally {
      await sql`RENAME TABLE old_mandate TO direct_debit_mandate, old_policy TO government_key_policy`.execute(db);
      vi.mocked(isFeatureEnabled).mockResolvedValue(true);
    }
  });
});
