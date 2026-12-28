import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import mysql from 'mysql2/promise';
import { sql, type RawBuilder } from 'kysely';

// Staff pages for developer apps against a real MariaDB built from the Flyway
// migrations. The suite owns its database because sql.test.ts resets the shared one.
vi.hoisted(() => {
  process.env.DB_NAME = `${process.env.DB_NAME ?? 'economy_test'}_apps`;
});
vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('next/headers', () => ({ headers: async () => new Headers() }));
vi.mock('next/server', () => ({ connection: async () => {} }));

import { HAS_DB, resetDb, testDbOptions, ALICE, BOB, CAROL } from './db';
import { assertDisposableDb } from './disposableDb';
import { db, uuidToBin } from '@/lib/db';
import type { Viewer } from '@/lib/auth/viewer';
import { PERMISSIONS, type Permission } from '@/lib/auth/policy';
import { getAppDetail, getAppsIndex } from '@/lib/services/developerAppsAdmin';
import { getKeyTrace, searchActivity } from '@/lib/services/appTrace';
import {
  ACTIVITY_PAGE_SIZE, activityQuery, addressUsersQuery, listActivity, sharedKeysQuery, type ActivitySubject,
} from '@/lib/sql/apiActivity';

const d = HAS_DB ? describe : describe.skip;

type SignedIn = Extract<Viewer, { anon: false }>;
const viewer = (...permissions: Permission[]): SignedIn => ({
  anon: false, keycloakSub: 'apps-test', minecraftUuid: CAROL, minecraftName: 'Carol',
  linked: true, role: 'admin', capabilities: ['player', 'admin'], permissions,
});

const APP = '11111111-2222-4333-8444-555555555555';
const OTHER = '99999999-2222-4333-8444-555555555555';
const SEEN = '198.51.100.7';
const UNDECLARED = '203.0.113.9';
// Everything only apps.trace may show.
const PRIVATE = [
  SEEN, UNDECLARED, '198.51.100.0/24', 'secret-handle', 'backup@private.test', 'support@private.test',
];
// What a reviewer opens; not shown for apps.suspend alone.
const LINKS = { websiteUrl: 'https://site.private.test', discordUrl: 'https://discord.private.test', sourceUrl: 'https://source.private.test' };

const rows = async <T>(q: RawBuilder<T>) => (await q.execute(db)).rows;
const run = (q: RawBuilder<unknown>) => q.execute(db);
const audit = () => rows(sql<{ path: string; target_type: string; target_id: string | null }>`
  SELECT path, target_type, target_id FROM explorer_audit ORDER BY audit_id`);

async function seed() {
  await run(sql`INSERT INTO api_keys (key_id, key_type, account_id, owner_uuid_bin, jwt_id, token, expires_at, label) VALUES
    (901, 'PERSONAL', 1, ${uuidToBin(ALICE)}, 'trace-jti-1', 'x', '2030-01-01', 'Shop till'),
    (902, 'PERSONAL', 1, ${uuidToBin(BOB)}, 'trace-jti-2', 'x', '2030-01-01', NULL)`);
  await run(sql`INSERT INTO developer_app (app_id, public_id, responsible_uuid_bin) VALUES
    (1, ${APP}, ${uuidToBin(ALICE)}), (2, ${OTHER}, ${uuidToBin(BOB)})`);
  const version = (id: number, app: number, state: string, name: string, submitted: string) => run(sql`
    INSERT INTO developer_app_version (version_id, app_id, state, name, description, permissions, permission_reason,
      website_url, discord_url, source_url, support_contact, discord_handle, backup_contact, hosting_provider, submitted_at, reviewed_by, reviewed_at)
    VALUES (${id}, ${app}, ${state}, ${name}, 'Sells things', 'balance.read,payments.create', 'To charge', 'https://site.private.test',
      'https://discord.private.test', 'https://source.private.test', 'support@private.test', 'secret-handle', 'backup@private.test',
      'ExampleHost', ${submitted}, ${state === 'APPROVED' ? uuidToBin(CAROL) : null}, ${state === 'APPROVED' ? submitted : null})`);
  await version(10, 1, 'APPROVED', 'Shop bot', '2026-12-01 10:00:00');
  await version(11, 1, 'SUBMITTED', 'Shop bot 2', '2026-12-20 10:00:00');
  await version(20, 2, 'SUBMITTED', 'Ledger reader', '2026-12-10 10:00:00');
  await run(sql`UPDATE developer_app SET live_version_id = 10 WHERE app_id = 1`);
  await run(sql`INSERT INTO developer_terms_acceptance (player_uuid_bin, app_id, terms_version, source_ip) VALUES (${uuidToBin(ALICE)}, 1, 1, ${SEEN})`);
  await run(sql`INSERT INTO developer_app_address (app_id, cidr, added_by) VALUES (1, '198.51.100.0/24', ${uuidToBin(ALICE)})`);
  await run(sql`INSERT INTO developer_app_grant (public_id, app_id, account_id, approver_uuid_bin, permissions, status)
    VALUES (UUID(), 1, 1, ${uuidToBin(BOB)}, 'balance.read', 'ACTIVE')`);
  await run(sql`INSERT INTO api_address_usage (subject_type, subject_id, source_ip, first_seen, last_seen, requests) VALUES
    ('APP', 1, ${SEEN}, NOW(3), NOW(3), 5), ('APP', 1, ${UNDECLARED}, NOW(3), NOW(3), 1),
    ('KEY', 901, ${SEEN}, NOW(3), NOW(3), 3), ('KEY', 901, ${UNDECLARED}, NOW(3), NOW(3), 2), ('KEY', 902, ${SEEN}, NOW(3), NOW(3), 1)`);
  // Enough rows for two pages of one address, plus one of each search subject.
  for (let i = 1; i <= ACTIVITY_PAGE_SIZE + 5; i++) {
    await run(sql`INSERT INTO api_activity (activity_id, key_id, authority_uuid_bin, method, route, outcome, source_ip)
      VALUES (${i}, 901, ${uuidToBin(ALICE)}, 'POST', '/api/v1/transfers', 200, ${SEEN})`);
  }
  await run(sql`INSERT INTO api_activity (activity_id, app_id, grant_id, authority_uuid_bin, method, route, outcome, txn_id, source_ip)
    VALUES (1000, 1, 1, ${uuidToBin(BOB)}, 'POST', '/api/v1/app/payments', 201, 4242, ${UNDECLARED})`);
}

d('developer app staff pages against migrated MariaDB', () => {
  beforeAll(async () => {
    assertDisposableDb();
    const options = testDbOptions();
    delete options.database;
    const connection = await mysql.createConnection(options);
    await connection.query(`CREATE DATABASE IF NOT EXISTS \`${process.env.DB_NAME}\``);
    await connection.end();
    await resetDb();
    await seed();
  }, 120_000);
  beforeEach(async () => { await run(sql`DELETE FROM explorer_audit`); });
  afterAll(async () => { await db.destroy(); });

  it('V79 grants the apps permissions to the admin role only', async () => {
    const granted = await rows(sql<{ role_key: string; permission: string }>`
      SELECT role_key, permission FROM explorer_role_permission WHERE permission LIKE 'apps.%' ORDER BY permission`);
    expect(granted).toEqual(['apps.preview', 'apps.review', 'apps.suspend', 'apps.trace'].map((permission) => ({ role_key: 'admin', permission })));
  });

  it('lists the queue longest waiting first, and searches and filters all apps', async () => {
    const all = await getAppsIndex(viewer('apps.review'), {});
    expect(all.queue.map((r) => [r.name, r.firstReview])).toEqual([['Ledger reader', true], ['Shop bot 2', false]]);
    expect(all.apps.map((r) => r.name)).toEqual(['Ledger reader', 'Shop bot']);
    for (const q of ['shop', 'Alice', APP]) {
      expect((await getAppsIndex(viewer('apps.review'), { q })).apps.map((r) => r.publicId), q).toEqual([APP]);
    }
    expect((await getAppsIndex(viewer('apps.review'), { status: 'SUSPENDED' })).apps).toEqual([]);
    expect((await getAppsIndex(viewer('apps.review'), { q: '%' })).apps).toEqual([]);
  });

  it('gives a viewer without apps.trace no address or contact', async () => {
    for (const permission of ['apps.review', 'apps.suspend'] as const) {
      const detail = await getAppDetail(viewer(permission), APP);
      expect(detail?.trace).toBeNull();
      const payload = JSON.stringify(detail);
      for (const value of PRIVATE) expect(payload, `${permission}: ${value}`).not.toContain(value);
    }
    const index = JSON.stringify(await getAppsIndex(viewer(...PERMISSIONS.filter((p) => p !== 'apps.trace')), {}));
    for (const value of PRIVATE) expect(index).not.toContain(value);
  });

  it('shows each apps permission only its own part of an app', async () => {
    const review = await getAppDetail(viewer('apps.review'), APP);
    expect(review?.can).toMatchObject({ review: true, suspend: false, decide: true });
    expect(review?.review?.pending).toMatchObject({ versionId: 11, permissions: ['balance.read', 'payments.create'] });
    expect(review?.review?.approved?.versionId).toBe(10);
    expect(review?.review?.pending).toMatchObject(LINKS);
    const suspend = await getAppDetail(viewer('apps.suspend'), APP);
    expect(suspend).toMatchObject({ review: null, trace: null, can: { suspend: true, decide: false } });
    for (const link of Object.values(LINKS)) expect(JSON.stringify(suspend)).not.toContain(link);
    const trace = await getAppDetail(viewer('apps.trace'), APP);
    expect(trace).toMatchObject({ review: null, can: { suspend: false, decide: false } });
    expect(trace?.trace?.contacts.pending?.discordHandle).toBe('secret-handle');
    expect(trace?.trace?.contacts.current?.versionId).toBe(10);
    expect(trace?.trace?.seen.map((s) => [s.sourceIp, s.declared]).sort()).toEqual([[SEEN, true], [UNDECLARED, false]]);
    expect(trace?.trace?.activity.rows.map((r) => r.txnId)).toEqual(['4242']);
    await expect(getAppDetail(viewer('api_keys.read'), APP)).rejects.toThrow('Forbidden.');
  });

  it('offers no decision to the responsible player', async () => {
    const own = { ...viewer('apps.review'), minecraftUuid: ALICE };
    expect((await getAppDetail(own, APP))?.can).toMatchObject({ own: true, decide: false });
  });

  it('records each view without putting an address in the audit log', async () => {
    await getAppDetail(viewer('apps.trace'), APP);
    await searchActivity(viewer('apps.trace'), { type: 'ip', q: SEEN });
    await searchActivity(viewer('apps.trace'), { type: 'key', q: '901' });
    await getKeyTrace(viewer('apps.trace', 'api_keys.read'), '901');
    expect(await audit()).toEqual([
      { path: '/admin/apps/[appId]/trace', target_type: 'developer_app', target_id: APP },
      { path: '/admin/apps/activity', target_type: 'global', target_id: null },
      { path: '/admin/apps/activity', target_type: 'api_key', target_id: '901' },
      { path: '/admin/api-keys/[id]/trace', target_type: 'api_key', target_id: '901' },
    ]);
  });

  it.each([
    ['ip', UNDECLARED, ['1000']],
    ['player', 'bob', ['1000']],
    ['player', BOB, ['1000']],
    ['app', 'Shop bot', ['1000']],
    ['app', APP, ['1000']],
    ['txn', '#4242', ['1000']],
  ])('searches by %s %s', async (type, q, ids) => {
    const found = await searchActivity(viewer('apps.trace'), { type, q });
    expect(found.error).toBeNull();
    expect(found.result?.rows.map((r) => r.id)).toEqual(ids);
  });

  it('lists the other keys and apps on an address, and the keys seen on several', async () => {
    const byAddress = await searchActivity(viewer('apps.trace'), { type: 'ip', q: SEEN });
    expect(byAddress.addressUsers?.map((u) => `${u.type}:${u.id}`).sort()).toEqual(['APP:1', 'KEY:901', 'KEY:902']);
    const landing = await searchActivity(viewer('apps.trace'), {});
    expect(landing.sharedKeys).toEqual([expect.objectContaining({ keyId: 901, ownerName: 'Alice', addresses: 2, requests: '5' })]);
  });

  it('pages older and back again by id', async () => {
    const first = await listActivity({ kind: 'key', value: 901 });
    expect(first.rows).toHaveLength(ACTIVITY_PAGE_SIZE);
    expect(first).toMatchObject({ newerThan: null, olderThan: '6' });
    const second = await listActivity({ kind: 'key', value: 901 }, { before: first.olderThan! });
    expect(second.rows.map((r) => r.id)).toEqual(['5', '4', '3', '2', '1']);
    expect(second).toMatchObject({ olderThan: null, newerThan: '5' });
    const back = await listActivity({ kind: 'key', value: 901 }, { after: second.newerThan! });
    expect(back.rows.map((r) => r.id)).toEqual(first.rows.map((r) => r.id));
    expect(back.newerThan).toBeNull();
  });

  it('refuses a term that cannot be searched without running a search', async () => {
    for (const [type, q] of [['ip', '10.0.0'], ['player', 'no such player'], ['app', 'nothing'], ['key', 'abc'], ['txn', '1; DROP']]) {
      const found = await searchActivity(viewer('apps.trace'), { type, q });
      expect(found.error, `${type} ${q}`).toBeTruthy();
      expect(found.result).toBeNull();
    }
  });

  it.each<[ActivitySubject, string]>([
    [{ kind: 'ip', value: SEEN }, 'idx_activity_ip'],
    [{ kind: 'player', value: ALICE }, 'idx_activity_authority'],
    [{ kind: 'app', value: 1 }, 'idx_activity_app'],
    [{ kind: 'key', value: 901 }, 'idx_activity_key'],
    [{ kind: 'txn', value: '4242' }, 'idx_activity_txn'],
  ])('reads %o through %s, on the first and on later pages', async (subject, index) => {
    for (const cursor of [{}, { before: '30' }, { after: '30' }]) {
      const query = activityQuery(subject, cursor, 51).compile(db);
      const plan = (await db.executeQuery<{ table: string; key: string | null; type: string }>({ ...query, sql: `EXPLAIN ${query.sql}` })).rows;
      const activity = plan.find((r) => r.table === 't');
      expect(activity?.key).toBe(index);
      expect(['ref', 'range']).toContain(activity?.type);
    }
  });

  it('reads the address and shared-key lists through an index', async () => {
    const explain = async (q: RawBuilder<unknown>, table: string) => {
      const query = q.compile(db);
      const plan = (await db.executeQuery<{ table: string; key: string | null }>({ ...query, sql: `EXPLAIN ${query.sql}` })).rows;
      return plan.find((r) => r.table === table)?.key;
    };
    expect(await explain(addressUsersQuery(SEEN), 'u')).toBe('idx_usage_ip');
    expect(await explain(sharedKeysQuery(), 'api_address_usage')).toBe('PRIMARY');
  });
});
