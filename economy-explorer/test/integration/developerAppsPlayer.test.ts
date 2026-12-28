import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import mysql from 'mysql2/promise';
import { readFileSync } from 'node:fs';
import { sql } from 'kysely';

vi.hoisted(() => {
  process.env.DB_NAME = `${process.env.DB_NAME ?? 'economy_test'}_apps_player`;
});

const state = vi.hoisted(() => ({
  viewer: null as unknown,
  cookies: new Map<string, string>(),
  rest: {} as Record<string, ReturnType<typeof vi.fn>>,
}));
vi.mock('@/lib/auth/viewer', () => ({ getViewer: async () => state.viewer }));
vi.mock('@/lib/auth/authjs', () => ({ auth: vi.fn(), signIn: vi.fn(), signOut: vi.fn() }));
vi.mock('next/server', async (original) => ({ ...(await original<object>()), connection: async () => {} }));
vi.mock('next/headers', () => ({
  headers: async () => new Headers(),
  cookies: async () => ({ get: (name: string) => (state.cookies.has(name) ? { name, value: state.cookies.get(name) } : undefined) }),
}));
vi.mock('next/cache', () => ({ revalidatePath: vi.fn() }));
vi.mock('next/navigation', () => ({
  redirect: (url: string) => { throw new Error(`NEXT_REDIRECT:${url}`); },
  notFound: () => { throw new Error('NEXT_NOT_FOUND'); },
}));
vi.mock('@/lib/treasuryApps', () => {
  for (const name of ['createDeveloperApp', 'saveAppDraft', 'submitApp', 'deleteDeveloperApp', 'createAppCredential',
    'revokeAppCredential', 'addAppAddress', 'removeAppAddress', 'addAppDomain', 'verifyAppDomain', 'setAppWebhook',
    'rotateAppWebhookSecret', 'deleteAppWebhook', 'testAppWebhook', 'decideConnect', 'lowerGrantLimits', 'revokeAppGrant',
    'issuePlayerKey', 'reissuePlayerKey', 'revokePlayerKey', 'labelPlayerKey']) state.rest[name] = vi.fn();
  return state.rest;
});

import { HAS_DB, ALICE, BOB, migrationFiles, resetDbThroughVersion, testDbOptions } from './db';
import { migrationSql } from './migrationSql';
import { db, uuidToBin } from '@/lib/db';
import { createHash } from 'node:crypto';
import { permissionsFor } from '../role-fixtures';
import type { Viewer } from '@/lib/auth/viewer';
import { TreasuryApiError } from '@/lib/treasury';
import { FeatureDisabledError } from '@/lib/featureFlags';
import { NotFoundError } from '@/lib/errors';
import * as service from '@/lib/services/developerApps';
import * as appActions from '@/lib/actions/developerApps';
import * as grantActions from '@/lib/actions/appGrants';
import * as keyActions from '@/lib/actions/playerKeys';
import { decideConnectAction } from '@/lib/actions/connect';
import ConnectPage from '@/app/connect/[appId]/page';
import DeveloperPage from '@/app/me/developer/page';

const d = HAS_DB ? describe : describe.skip;

const viewer = (uuid: string, role: 'player' | 'admin'): Viewer => ({
  anon: false, keycloakSub: `it-${uuid}`, minecraftUuid: uuid, minecraftName: 'P', linked: true,
  role, capabilities: ['player', role], permissions: permissionsFor('player', role),
});
/** Alice holds apps.preview (admin); Bob is a plain player. */
const alice = viewer(ALICE, 'admin');
const bob = viewer(BOB, 'player');
const bobPreview = viewer(BOB, 'admin');

const APP = '11111111-1111-4111-8111-111111111111';
const DRAFT_APP = '22222222-2222-4222-8222-222222222222';
const GRANT = '33333333-3333-4333-8333-333333333333';
const TOKEN = 'link-token-abcdef123456';

async function seedApps() {
  await sql`INSERT IGNORE INTO explorer_identity (keycloak_sub, player_uuid_bin, minecraft_name, linked_by) VALUES
    ('it-alice-link', ${uuidToBin(ALICE)}, 'Alice', 'test'), ('it-bob-link', ${uuidToBin(BOB)}, 'Bob', 'test')`.execute(db);
  await sql`INSERT INTO developer_app (app_id, public_id, responsible_uuid_bin, live_version_id) VALUES
    (1, ${APP}, ${uuidToBin(ALICE)}, 1), (2, ${DRAFT_APP}, ${uuidToBin(ALICE)}, NULL)`.execute(db);
  await sql`INSERT INTO developer_app_version (version_id, app_id, state, name, description, permissions, permission_reason,
      return_url, support_contact, discord_handle, backup_contact, hosting_provider) VALUES
    (1, 1, 'APPROVED', 'Shop', 'A shop', 'balance.read,payments.create', 'To charge', 'https://shop.example/done', 's', 'h', 'b', 'p'),
    (2, 2, 'DRAFT', 'Secret draft', 'd', 'balance.read', 'r', NULL, 's', 'h', 'b', 'p')`.execute(db);
  for (const [token, ref, expires, used] of [
    [TOKEN, 'order-1042', 1, false], ['used-link-token-000000', 'order-used', 1, true], ['old-link-token-0000000', 'order-old', -1, false],
  ] as const) {
    await sql`INSERT INTO developer_app_link (app_id, token_hash, customer_ref, expires_at, used_at)
      VALUES (1, ${createHash('sha256').update(token).digest()}, ${ref}, NOW() + INTERVAL ${expires} DAY, ${used ? new Date() : null})`.execute(db);
  }
  await sql`INSERT INTO developer_app_webhook (app_id, target_url, secret) VALUES (1, 'https://shop.example/hook', REPEAT('a', 64))`.execute(db);
  // Alice approved a grant on Acme's account (#3), which she is proprietor of.
  await sql`INSERT INTO developer_app_grant (grant_id, public_id, app_id, account_id, firm_id, approver_uuid_bin, permissions,
      payment_limit, daily_limit, status) VALUES
    (1, ${GRANT}, 1, 3, 1, ${uuidToBin(ALICE)}, 'balance.read,payments.create', 10.00, 100.00, 'ACTIVE')`.execute(db);
  await sql`INSERT INTO ledger_txns (txn_id, settlement_time, message, initiator_uuid_bin, plugin_system)
    VALUES (900, NOW(), 'app payment', ${uuidToBin(ALICE)}, 'treasury-api')`.execute(db);
  await sql`INSERT INTO ledger_postings (txn_id, account_id, amount) VALUES (900, 3, -4.50), (900, 2, 4.50)`.execute(db);
  await sql`INSERT INTO api_activity (app_id, grant_id, method, route, outcome, txn_id, source_ip)
    VALUES (1, 1, 'POST', '/api/v1/app/payments', 201, 900, '203.0.113.9')`.execute(db);
  await sql`INSERT INTO api_keys (key_id, key_type, account_id, firm_id, owner_uuid_bin, jwt_id, expires_at) VALUES
    (501, 'PERSONAL', 1, NULL, ${uuidToBin(ALICE)}, UUID(), NOW() + INTERVAL 1 DAY),
    (502, 'BUSINESS', NULL, 1, ${uuidToBin(BOB)}, UUID(), NOW() + INTERVAL 1 DAY),
    (503, 'PERSONAL', 2, NULL, ${uuidToBin(BOB)}, UUID(), NOW() + INTERVAL 1 DAY)`.execute(db);
}

d('developer apps against the real schema', () => {
  beforeAll(async () => {
    const database = process.env.DB_NAME!;
    const server = testDbOptions();
    delete server.database;
    const admin = await mysql.createConnection(server);
    try { await admin.query(`CREATE DATABASE IF NOT EXISTS \`${database}\``); } finally { await admin.end(); }
    await resetDbThroughVersion(78);
  });
  afterAll(async () => { await db.destroy(); });
  beforeEach(() => {
    state.cookies.clear();
    for (const fn of Object.values(state.rest)) fn.mockReset();
  });

  // Order matters: this block runs on the schema before V79, where any query on a
  // V79 table or on api_keys.label fails.
  it('before V79, with the gate shut, everything is a 404 and the developer page reads as before', async () => {
    await sql`INSERT INTO api_keys (key_type, account_id, owner_uuid_bin, jwt_id, expires_at)
      VALUES ('PERSONAL', 2, ${uuidToBin(BOB)}, UUID(), NOW() + INTERVAL 1 DAY)`.execute(db);
    state.viewer = bob;
    await expect(DeveloperPage()).resolves.toBeTruthy();
    for (const call of [
      () => service.listMyApps(bob), () => service.listMyGrants(bob), () => service.loadOwnApp(bob, APP),
      () => service.loadConnectTarget(bob, APP), () => service.requireMyKey(bob, 1),
      () => appActions.createCredentialAction(APP), () => grantActions.revokeGrantAction(GRANT),
      () => keyActions.revokeKeyAction(1),
      () => decideConnectAction({ appId: APP, versionId: 1, customer: false, decision: 'approve', accountId: 2 }),
    ]) await expect(call()).rejects.toThrow(FeatureDisabledError);
    for (const fn of Object.values(state.rest)) expect(fn).not.toHaveBeenCalled();
  });

  describe('with V79 applied', () => {
    beforeAll(async () => {
      const conn = await mysql.createConnection({ ...testDbOptions(), multipleStatements: true, flags: ['-IGNORE_SPACE'] });
      try {
        for (const file of migrationFiles().filter((f) => Number(/V(\d+)__/.exec(f)![1]) > 78)) {
          await conn.query(migrationSql(readFileSync(file, 'utf8')));
        }
      } finally { await conn.end(); }
      await seedApps();
    });

    it('shows a developer only their own apps, without secrets or customer addresses', async () => {
      expect((await service.listMyApps(alice)).map((a) => a.publicId)).toEqual([DRAFT_APP, APP]);
      expect(await service.listMyApps(bobPreview)).toEqual([]);
      const mine = await service.loadOwnApp(alice, APP);
      expect(mine.customers.map((c) => c.grantId)).toEqual([GRANT]);
      expect(JSON.stringify(mine)).not.toContain('a'.repeat(64));
      expect(JSON.stringify(mine)).not.toContain('203.0.113.9');
      await expect(service.loadOwnApp(bobPreview, APP)).rejects.toThrow(NotFoundError);
    });

    it('refuses another player every action on an app, grant or key that is not theirs', async () => {
      state.viewer = bobPreview;
      for (const call of [
        () => appActions.saveDraftAction(APP, {}), () => appActions.submitAppAction(APP, true),
        () => appActions.deleteAppAction(APP), () => appActions.createCredentialAction(APP),
        () => appActions.revokeCredentialAction(APP, 1), () => appActions.addAddressAction(APP, '203.0.113.1', ''),
        () => appActions.removeAddressAction(APP, 1), () => appActions.addDomainAction(APP, 'a.example.com'),
        () => appActions.verifyDomainAction(APP, 'a.example.com'),
        () => appActions.saveAppWebhookAction(APP, 'https://evil.example/', true),
        () => appActions.rotateAppSecretAction(APP), () => appActions.deleteAppWebhookAction(APP),
        () => appActions.testAppWebhookAction(APP),
        () => keyActions.reissueKeyAction(501), () => keyActions.revokeKeyAction(501),
        // Bob issued key 502, but he is not Acme's proprietor.
        () => keyActions.revokeKeyAction(502), () => keyActions.labelKeyAction(502, 'x'),
      ]) await expect(call()).rejects.toThrow(NotFoundError);
      await expect(grantActions.revokeGrantAction(GRANT)).rejects.toThrow(NotFoundError);
      await expect(grantActions.lowerLimitsAction(GRANT, '1', '2')).rejects.toThrow(NotFoundError);
      for (const fn of Object.values(state.rest)) expect(fn).not.toHaveBeenCalled();
    });

    it('lets the proprietor manage the firm key and their own, and issue only for what they own', async () => {
      state.viewer = alice;
      state.rest.revokePlayerKey!.mockResolvedValue(undefined);
      await expect(keyActions.revokeKeyAction(502)).resolves.toMatchObject({ ok: true });
      await expect(keyActions.revokeKeyAction(503)).rejects.toThrow(NotFoundError);
      state.rest.issuePlayerKey!.mockResolvedValue({ keyId: 600, token: 'jwt-secret-token', expiresAt: '2027-01-01T00:00:00Z' });
      await expect(keyActions.issueKeyAction({ type: 'BUSINESS', firmId: 2, label: '' })).resolves.toMatchObject({ ok: false });
      await expect(keyActions.issueKeyAction({ type: 'BUSINESS', firmId: 1, accountId: 2, label: '' })).resolves.toMatchObject({ ok: false });
      expect(state.rest.issuePlayerKey).not.toHaveBeenCalled();
      await expect(keyActions.issueKeyAction({ type: 'PERSONAL', label: ' Bot ' })).resolves.toMatchObject({ ok: true, token: 'jwt-secret-token' });
      expect(state.rest.issuePlayerKey).toHaveBeenCalledWith({ type: 'PERSONAL', accountId: 1, label: 'Bot' });
      const audit = await sql<{ rows: string }>`SELECT GROUP_CONCAT(CONCAT_WS(' ', action, target_id, after_json)) AS \`rows\` FROM explorer_audit`.execute(db);
      expect(audit.rows[0]!.rows).toContain('api_key.issue');
      expect(audit.rows[0]!.rows).not.toContain('jwt-secret-token');
    });

    it('offers only the visitor’s own accounts, and an unapproved app only to its responsible player', async () => {
      expect((await service.connectAccounts(alice)).map((a) => a.accountId)).toEqual([1, 3]);
      expect((await service.connectAccounts(bobPreview)).map((a) => a.accountId)).toEqual([2]);
      await expect(service.loadConnectTarget(bobPreview, DRAFT_APP)).rejects.toThrow(NotFoundError);
      await expect(service.loadConnectTarget(alice, DRAFT_APP)).resolves.toMatchObject({ version: { name: 'Secret draft' } });
      await expect(service.loadConnectTarget(bobPreview, APP)).resolves.toMatchObject({ version: { permissions: ['balance.read', 'payments.create'] } });
    });

    it('sends the link token from the cookie, refuses other accounts, and returns only where REST says', async () => {
      state.viewer = bobPreview;
      const decide = (over: Record<string, unknown> = {}) => decideConnectAction({
        appId: APP, versionId: 1, customer: true, customerRef: 'order-1042', decision: 'approve', accountId: 2, paymentLimit: '5', dailyLimit: '20', ...over,
      });
      await expect(decide({ accountId: 3 })).resolves.toMatchObject({ ok: false });
      await expect(decide({ paymentLimit: '0' })).resolves.toMatchObject({ ok: false });
      await expect(decide()).resolves.toMatchObject({ ok: false, error: expect.stringContaining('link was lost') });
      expect(state.rest.decideConnect).not.toHaveBeenCalled();

      state.cookies.set(`app_link_${APP}`, TOKEN);
      state.rest.decideConnect!.mockResolvedValue({ grantId: GRANT, status: 'pending', returnUrl: 'https://shop.example/done?x=1' });
      await expect(decide({ returnUrl: 'https://evil.example/' })).resolves.toEqual({
        ok: true, status: 'pending', grantId: GRANT,
        redirectTo: `https://shop.example/done?x=1&status=pending&grant_id=${GRANT}`,
      });
      expect(state.rest.decideConnect).toHaveBeenCalledWith(APP, {
        decision: 'approve', accountId: 2, versionId: 1, linkToken: TOKEN, paymentLimit: '5', dailyLimit: '20',
      });
      const audit = await sql<{ rows: string }>`SELECT GROUP_CONCAT(CONCAT_WS(' ', path, after_json)) AS \`rows\` FROM explorer_audit`.execute(db);
      expect(audit.rows[0]!.rows).not.toContain(TOKEN);
    });

    it('tells the customer to confirm in game on a pending answer, and reads only the three statuses', async () => {
      state.viewer = bobPreview;
      const decide = (decision: 'approve' | 'decline' = 'approve') => decideConnectAction({
        appId: APP, versionId: 1, customer: false, decision, accountId: 2, paymentLimit: '5', dailyLimit: '20',
      });
      for (const [status, decision] of [['approved', 'approve'], ['pending', 'approve'], ['declined', 'decline']] as const) {
        state.rest.decideConnect!.mockResolvedValue({ grantId: GRANT, status });
        await expect(decide(decision)).resolves.toMatchObject({ ok: true, status });
      }
      for (const answer of [{ grantId: GRANT, status: 'PENDING' }, { status: 'pending' }, { grantId: GRANT }]) {
        state.rest.decideConnect!.mockResolvedValue(answer);
        await expect(decide()).resolves.toMatchObject({ ok: false });
      }
    });

    it('refuses consent to a version the page did not show', async () => {
      state.viewer = bobPreview;
      for (const decision of ['approve', 'decline'] as const) {
        await expect(decideConnectAction({ appId: APP, versionId: 2, customer: false, decision, accountId: 2 }))
          .resolves.toMatchObject({ ok: false, error: expect.stringContaining('Reload') });
      }
      expect(state.rest.decideConnect).not.toHaveBeenCalled();
      // Approved between the check here and the one in REST.
      state.rest.decideConnect!.mockRejectedValue(new TreasuryApiError('Version changed.', 409, 'VERSION_CHANGED'));
      await expect(decideConnectAction({ appId: APP, versionId: 1, customer: false, decision: 'decline', accountId: 2 }))
        .resolves.toMatchObject({ ok: false, error: expect.stringContaining('Reload') });
    });

    it('shows whose link it is, and refuses a missing, used, expired or swapped one', async () => {
      state.viewer = bobPreview;
      const page = async () => JSON.stringify(await ConnectPage({
        params: Promise.resolve({ appId: APP }), searchParams: Promise.resolve({ customer: '1' }),
      }));
      for (const [token, shown] of [[TOKEN, 'order-1042'], ['unknown-token-00000000', 'not valid'],
        ['used-link-token-000000', 'already been used'], ['old-link-token-0000000', 'has expired']] as const) {
        state.cookies.set(`app_link_${APP}`, token);
        const html = await page();
        expect(html).toContain(shown);
        expect(html.includes('"versionId":1')).toBe(token === TOKEN);
        const outcome = await decideConnectAction({
          appId: APP, versionId: 1, customer: true, customerRef: 'someone-else', decision: 'approve',
          accountId: 2, paymentLimit: '5', dailyLimit: '20',
        });
        expect(outcome).toMatchObject({ ok: false });
      }
      expect(state.rest.decideConnect).not.toHaveBeenCalled();
    });

    it('passes the API’s own refusals to the form', async () => {
      state.viewer = alice;
      const fields = { name: 'n', description: 'd', permissions: ['balance.read'], permissionReason: 'r',
        supportContact: 's', discordHandle: 'h', backupContact: 'b', hostingProvider: 'p' };
      for (const [status, code, message] of [[409, 'APP_LIMIT', 'You can have at most 10 apps.'],
        [400, 'BAD_REQUEST', 'name must not contain control or invisible characters']] as const) {
        state.rest.createDeveloperApp!.mockRejectedValue(new TreasuryApiError(message, status, code));
        await expect(appActions.createAppAction(fields, null)).resolves.toEqual({ ok: false, error: message });
      }
    });

    it('shows a grant to its approver with payments, and lets limits only go down', async () => {
      const [grant] = await service.listMyGrants(alice);
      expect(grant).toMatchObject({ grantId: GRANT, holdsAccount: true, payments: [{ txnId: 900, amount: '4.50' }] });
      expect(await service.listMyGrants(bobPreview)).toEqual([]);
      state.viewer = alice;
      await expect(grantActions.lowerLimitsAction(GRANT, '11', '50')).resolves.toMatchObject({ ok: false });
      expect(state.rest.lowerGrantLimits).not.toHaveBeenCalled();
      await expect(grantActions.lowerLimitsAction(GRANT, '10', '50')).resolves.toEqual({ ok: true });
      expect(state.rest.lowerGrantLimits).toHaveBeenCalledWith(GRANT, '10', '50');
    });
  });
});
