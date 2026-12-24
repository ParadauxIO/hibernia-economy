import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import mysql from 'mysql2/promise';
import { sql } from 'kysely';

// /admin/account-redirects against a real MariaDB built from the Flyway
// migrations. The suite owns its database (DB_NAME + '_redirects') because
// sql.test.ts resets the shared one. Only treasury-rest-api, the table's one
// writer, is replaced.
vi.hoisted(() => {
  process.env.DB_NAME = `${process.env.DB_NAME ?? 'economy_test'}_redirects`;
});
vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('next/headers', () => ({ headers: async () => new Headers() }));
vi.mock('@/lib/treasury', () => ({ setAccountRedirect: vi.fn(), deleteAccountRedirect: vi.fn() }));

import { HAS_DB, resetDb, testDbOptions, uuid, ALICE } from './db';
import { permissionsFor } from '../role-fixtures';
import { db } from '@/lib/db';
import { getViewer, type Viewer } from '@/lib/auth/viewer';
import type { Permission } from '@/lib/auth/policy';
import { findAccountRedirect, listAccountRedirects, listNameClashesWithoutRedirect, listRedirectTargets } from '@/lib/sql/accountRedirects';
import { getAccountRedirectsAdmin, removeAccountRedirect, reviewAccountRedirect, saveAccountRedirect } from '@/lib/services/accountRedirects';
import { deleteAccountRedirect, setAccountRedirect } from '@/lib/treasury';

const d = HAS_DB ? describe : describe.skip;

// Players. The hex is what seed-style SQL stores; uuid() is what the explorer shows.
const INTERIOR = '0000000000000000000000000000A001'; // named like gov account 201, redirected to it
const OREGON = '0000000000000000000000000000A002'; // named like gov account 202, no redirect
const NAMELESS = '0000000000000000000000000000A003'; // name never learned, redirected to 204
const NEVER_SEEN = '0000000000000000000000000000A004'; // no economy_players row, redirected to archived 203
const RETIRED = '0000000000000000000000000000A005'; // named like the archived gov account 203
const HEXNAMED = '0000000000000000000000000000A006'; // name never learned; gov account 205 is named with the same hex
const AVALON = '0000000000000000000000000000A007'; // lower-case spelling of gov account 206's name
const CLOSED = '0000000000000000000000000000A008'; // named like the archived gov account 207, redirected to 204

type SignedIn = Extract<Viewer, { anon: false }>;
const viewer = (permissions: readonly Permission[]): SignedIn => ({
  anon: false, keycloakSub: 'redirects-test', minecraftUuid: ALICE, minecraftName: 'Alice', linked: true,
  role: 'admin', capabilities: ['player', 'admin'], permissions,
});
const admin = viewer(permissionsFor('admin'));
const manager = viewer(['account_redirects.read', 'account_redirects.manage']);

async function seedRedirects() {
  await sql`INSERT INTO accounts (account_id, account_type, owner_uuid_bin, display_name, is_archived) VALUES
    (201, 'GOVERNMENT', UNHEX('0000000000000000000000000000601C'), 'GovInterior', 0),
    (202, 'GOVERNMENT', UNHEX('0000000000000000000000000000601C'), 'DCGovernmentOR', 0),
    (203, 'GOVERNMENT', UNHEX('0000000000000000000000000000601C'), 'GovRetired', 1),
    (204, 'GOVERNMENT', UNHEX('0000000000000000000000000000601C'), 'GovLegacy', 0),
    (205, 'GOVERNMENT', UNHEX('0000000000000000000000000000601C'), ${HEXNAMED}, 0),
    (206, 'GOVERNMENT', UNHEX('0000000000000000000000000000601C'), 'DCGovernmentAV', 0),
    (207, 'GOVERNMENT', UNHEX('0000000000000000000000000000601C'), 'GovClosed', 1),
    (211, 'PERSONAL', UNHEX(${INTERIOR}), 'interior wallet', 0),
    (212, 'PERSONAL', UNHEX(${OREGON}), 'oregon wallet', 0),
    (217, 'PERSONAL', UNHEX(${AVALON}), 'avalon wallet', 1)`.execute(db);
  await sql`INSERT INTO account_balances_mat (account_id, balance) VALUES (211, 84.46), (212, 27219.84)`.execute(db);
  await sql`INSERT INTO economy_players (player_uuid_bin, current_name, last_seen) VALUES
    (UNHEX(${INTERIOR}), 'GovInterior', '2026-03-01 10:00:00'),
    (UNHEX(${OREGON}), 'DCGovernmentOR', '2026-03-02 10:00:00'),
    (UNHEX(${NAMELESS}), ${NAMELESS}, '2026-03-03 10:00:00'),
    (UNHEX(${RETIRED}), 'GovRetired', '2026-03-04 10:00:00'),
    (UNHEX(${HEXNAMED}), ${HEXNAMED}, '2026-03-05 10:00:00'),
    (UNHEX(${AVALON}), 'dcgovernmentav', '2026-03-06 10:00:00'),
    (UNHEX(${CLOSED}), 'GovClosed', '2026-03-07 10:00:00')`.execute(db);
  await sql`INSERT INTO account_redirects (redirect_uuid_bin, account_id, note, created_at) VALUES
    (UNHEX(${INTERIOR}), 201, 'EssentialsX legacy gov ledger', '2026-02-01 09:00:00'),
    (UNHEX(${NAMELESS}), 204, NULL, '2026-02-02 09:00:00'),
    (UNHEX(${NEVER_SEEN}), 203, 'points at a retired account', '2026-02-03 09:00:00'),
    (UNHEX(${CLOSED}), 204, NULL, '2026-02-04 09:00:00')`.execute(db);
}

d('account redirects against migrated MariaDB', () => {
  beforeAll(async () => {
    if (!/test/i.test(process.env.DB_NAME ?? '')) throw new Error('Requires disposable test database');
    const options = testDbOptions();
    delete options.database;
    const connection = await mysql.createConnection(options);
    await connection.query(`CREATE DATABASE IF NOT EXISTS \`${process.env.DB_NAME}\``);
    await connection.end();
    await resetDb();
    await seedRedirects();
  }, 60_000);
  beforeEach(async () => {
    vi.mocked(getViewer).mockResolvedValue(admin);
    vi.mocked(setAccountRedirect).mockReset();
    vi.mocked(deleteAccountRedirect).mockReset();
    await sql`DELETE FROM explorer_audit`.execute(db);
  });
  afterAll(async () => { await db.destroy(); });

  it('V67 grants both permissions to the admin role and to no other role', async () => {
    const granted = await sql<{ role_key: string; permission: string }>`
      SELECT role_key, permission FROM explorer_role_permission WHERE permission LIKE 'account\\_redirects.%' ORDER BY permission
    `.execute(db);
    expect(granted.rows).toEqual([
      { role_key: 'admin', permission: 'account_redirects.manage' },
      { role_key: 'admin', permission: 'account_redirects.read' },
    ]);
  });

  it('lists every redirect with its player, target, unused wallet and whether the name clashes', async () => {
    const rows = await listAccountRedirects();
    expect(rows.map((r) => r.account_id)).toEqual([201, 204, 204, 203]); // by target name: GovInterior, GovLegacy, GovRetired
    expect(rows[0]).toEqual({
      player_uuid: uuid(INTERIOR), player_name: 'GovInterior', player_last_seen: new Date('2026-03-01T10:00:00Z'),
      account_id: 201, account_name: 'GovInterior', account_type: 'GOVERNMENT', account_archived: false,
      note: 'EssentialsX legacy gov ledger', created_at: new Date('2026-02-01T09:00:00Z'),
      wallet: { account_id: 211, balance: '84.46', archived: false },
      name_clash: true,
    });
    // A name that was never learned is not a name, so it shows none and cannot clash.
    expect(rows[1]).toMatchObject({ player_uuid: uuid(NAMELESS), player_name: null, account_id: 204, note: null, wallet: null, name_clash: false });
    // Sharing a name with an archived government account is not a clash: Treasury only refuses for active ones.
    expect(rows[2]).toMatchObject({ player_uuid: uuid(CLOSED), player_name: 'GovClosed', account_id: 204, name_clash: false });
    // A UUID nobody has joined with still lists, and an archived target is flagged.
    expect(rows[3]).toMatchObject({ player_uuid: uuid(NEVER_SEEN), player_name: null, player_last_seen: null, account_id: 203, account_archived: true, wallet: null, name_clash: false });
  });

  it('finds named players who share a name with an active government account and have no redirect', async () => {
    const rows = await listNameClashesWithoutRedirect();
    // Not GovInterior or GovClosed (redirected), GovRetired (account archived) or the hex-named pair (no real name).
    expect(rows).toEqual([
      { player_uuid: uuid(AVALON), player_name: 'dcgovernmentav', player_last_seen: new Date('2026-03-06T10:00:00Z'),
        account_id: 206, account_name: 'DCGovernmentAV', wallet: { account_id: 217, balance: '0.00', archived: true } },
      { player_uuid: uuid(OREGON), player_name: 'DCGovernmentOR', player_last_seen: new Date('2026-03-02T10:00:00Z'),
        account_id: 202, account_name: 'DCGovernmentOR', wallet: { account_id: 212, balance: '27219.84', archived: false } },
    ]);
  });

  it('stops listing a clash once that player has a redirect', async () => {
    await sql`INSERT INTO account_redirects (redirect_uuid_bin, account_id) VALUES (UNHEX(${OREGON}), 202)`.execute(db);
    try {
      expect((await listNameClashesWithoutRedirect()).map((c) => c.player_name)).toEqual(['dcgovernmentav']);
      expect(await findAccountRedirect(uuid(OREGON))).toEqual({ account_id: 202, account_name: 'DCGovernmentOR', note: null });
    } finally {
      await sql`DELETE FROM account_redirects WHERE redirect_uuid_bin = UNHEX(${OREGON})`.execute(db);
    }
    expect(await findAccountRedirect(uuid(OREGON))).toBeNull();
  });

  it('offers only active government accounts as targets', async () => {
    const targets = await listRedirectTargets();
    expect(targets.map((t) => t.account_id).filter((id) => id === 203 || id === 207)).toEqual([]); // archived
    expect(targets.map((t) => t.account_id)).toEqual(expect.arrayContaining([5, 201, 202, 204, 206]));
    expect(targets.every((t) => ![1, 2, 3, 4, 211].includes(t.account_id))).toBe(true); // personal, business, system
    const position = (name: string) => targets.findIndex((t) => t.display_name === name);
    expect([position('City Hall'), position('DCGovernmentAV'), position('DCGovernmentOR'), position('GovInterior'), position('GovLegacy')])
      .toEqual([...targets.keys()].filter((i) => ['City Hall', 'DCGovernmentAV', 'DCGovernmentOR', 'GovInterior', 'GovLegacy'].includes(targets[i]?.display_name ?? '')));
  });

  describe('the admin page read', () => {
    it('needs account_redirects.read and records the view', async () => {
      vi.mocked(getViewer).mockResolvedValue(viewer(permissionsFor('moderator')));
      await expect(getAccountRedirectsAdmin()).rejects.toThrow('Forbidden');
      expect((await sql`SELECT 1 FROM explorer_audit`.execute(db)).rows).toHaveLength(0);

      vi.mocked(getViewer).mockResolvedValue(admin);
      const data = await getAccountRedirectsAdmin();
      expect(data.redirects).toHaveLength(4);
      expect(data.clashes).toHaveLength(2);
      const audit = await sql<{ action: string; path: string; target_type: string }>`SELECT action, path, target_type FROM explorer_audit`.execute(db);
      expect(audit.rows).toEqual([{ action: 'view', path: '/admin/account-redirects', target_type: 'global' }]);
    });

    it('shows wallet balances only to viewers who may read any account', async () => {
      const full = await getAccountRedirectsAdmin();
      expect(full.redirects[0]?.wallet).toEqual({ account_id: 211, balance: '84.46', archived: false });
      expect(full.clashes[1]?.wallet?.balance).toBe('27219.84');

      vi.mocked(getViewer).mockResolvedValue(manager);
      const limited = await getAccountRedirectsAdmin();
      expect(limited.redirects[0]?.wallet).toEqual({ account_id: 211, balance: null, archived: false });
      expect(limited.clashes.map((c) => c.wallet?.balance)).toEqual([null, null]);
    });
  });

  describe('the review before a change', () => {
    it('resolves a player by name in any case, with the wallet Vault would stop using', async () => {
      const review = await reviewAccountRedirect(admin, { player: ' dcgovernmentor ', accountId: 202, expectedAccountId: null });
      expect(review).toEqual({
        player: { uuid: uuid(OREGON), name: 'DCGovernmentOR', known: true, lastSeen: '2026-03-02T10:00:00.000Z' },
        current: null,
        target: { accountId: 202, name: 'DCGovernmentOR' },
        wallet: { accountId: 212, balance: '$27,219.84' },
      });
      expect((await reviewAccountRedirect(manager, { player: 'DCGovernmentOR', accountId: 202, expectedAccountId: null })).wallet)
        .toEqual({ accountId: 212, balance: null });
    });

    it('resolves a UUID typed with or without dashes, including one nobody has joined with', async () => {
      const dashed = await reviewAccountRedirect(admin, { player: uuid(OREGON).toUpperCase(), accountId: 202, expectedAccountId: null });
      const bare = await reviewAccountRedirect(admin, { player: OREGON, accountId: 202, expectedAccountId: null });
      expect(dashed.player).toEqual(bare.player);
      expect(bare.player.uuid).toBe(uuid(OREGON));

      const unseen = '0000000000000000000000000000A0FF';
      expect(await reviewAccountRedirect(admin, { player: unseen, accountId: 204, expectedAccountId: null })).toEqual({
        player: { uuid: uuid(unseen), name: null, known: false, lastSeen: null },
        current: null, target: { accountId: 204, name: 'GovLegacy' }, wallet: null,
      });
    });

    it('shows a player whose name was never learned as known but unnamed', async () => {
      const review = await reviewAccountRedirect(admin, { player: uuid(NAMELESS), accountId: 201, expectedAccountId: 204 });
      expect(review.player).toEqual({ uuid: uuid(NAMELESS), name: null, known: true, lastSeen: null });
      expect(review.current).toEqual({ accountId: 204, accountName: 'GovLegacy', note: null });
    });

    it('refuses names it cannot resolve and the empty UUID', async () => {
      await expect(reviewAccountRedirect(admin, { player: 'NoSuchPlayer', accountId: 202, expectedAccountId: null }))
        .rejects.toThrow('No player named “NoSuchPlayer” has been seen on this economy. Enter their UUID instead.');
      await expect(reviewAccountRedirect(admin, { player: '   ', accountId: 202, expectedAccountId: null })).rejects.toThrow('Enter a player name or UUID.');
      await expect(reviewAccountRedirect(admin, { player: '00000000-0000-0000-0000-000000000000', accountId: 202, expectedAccountId: null }))
        .rejects.toThrow('not the empty UUID');
    });

    it('refuses a second redirect for a player, and an edit of a redirect that changed', async () => {
      await expect(reviewAccountRedirect(admin, { player: 'GovInterior', accountId: 204, expectedAccountId: null }))
        .rejects.toThrow('GovInterior already has a redirect to account #201. Change it in the table instead.');
      await expect(reviewAccountRedirect(admin, { player: uuid(INTERIOR), accountId: 204, expectedAccountId: 204 }))
        .rejects.toThrow('This redirect changed since you opened the page.');
      await expect(reviewAccountRedirect(admin, { player: uuid(OREGON), accountId: 204, expectedAccountId: 202 }))
        .rejects.toThrow('This redirect changed since you opened the page.');
    });

    it('accepts only an active government account as a new target', async () => {
      const to = (accountId: number) => reviewAccountRedirect(admin, { player: uuid(OREGON), accountId, expectedAccountId: null });
      await expect(to(1)).rejects.toThrow('A redirect can only point at a government account.');
      await expect(to(3)).rejects.toThrow('A redirect can only point at a government account.');
      await expect(to(203)).rejects.toThrow('A redirect can only point at an active account.');
      await expect(to(999_999)).rejects.toThrow('Account #999999 does not exist.');
    });

    it('lets a redirect keep its archived target, so its note can still be edited', async () => {
      const review = await reviewAccountRedirect(admin, { player: uuid(NEVER_SEEN), accountId: 203, expectedAccountId: 203 });
      expect(review.current?.accountId).toBe(203);
      expect(review.target).toEqual({ accountId: 203, name: 'GovRetired' });
    });

    it('needs account_redirects.manage', async () => {
      await expect(reviewAccountRedirect(viewer(['account_redirects.read']), { player: uuid(OREGON), accountId: 202, expectedAccountId: null }))
        .rejects.toThrow('Forbidden');
    });
  });

  describe('changes', () => {
    const auditRows = async () => (await sql<{ action: string; path: string; target_type: string; target_id: string; before_json: string | null; after_json: string | null; actor_name: string }>`
      SELECT action, path, target_type, target_id, before_json, after_json, actor_name FROM explorer_audit ORDER BY audit_id
    `.execute(db)).rows.map((r) => ({ ...r, before_json: r.before_json && JSON.parse(r.before_json), after_json: r.after_json && JSON.parse(r.after_json) }));

    it('asks the API to create the redirect and audits what the API reports', async () => {
      const playerUuid = uuid(OREGON);
      vi.mocked(setAccountRedirect).mockResolvedValue({ previous: null, current: { playerUuid, accountId: 202, note: 'legacy ledger' } });
      await saveAccountRedirect(manager, { playerUuid: playerUuid.toUpperCase(), accountId: 202, note: '  legacy ledger  ', expectedAccountId: null });
      expect(setAccountRedirect).toHaveBeenCalledExactlyOnceWith(playerUuid, { accountId: 202, note: 'legacy ledger', expectedAccountId: null });
      expect(await auditRows()).toEqual([{
        action: 'account_redirect.create', path: '/admin/account-redirects', target_type: 'account_redirect', target_id: playerUuid,
        before_json: null, after_json: { accountId: 202, note: 'legacy ledger' }, actor_name: 'Alice',
      }]);
    });

    it('audits a retarget with the redirect before and after', async () => {
      const playerUuid = uuid(INTERIOR);
      vi.mocked(setAccountRedirect).mockResolvedValue({
        previous: { playerUuid, accountId: 201, note: 'EssentialsX legacy gov ledger' }, current: { playerUuid, accountId: 204, note: null },
      });
      await saveAccountRedirect(manager, { playerUuid, accountId: 204, note: '   ', expectedAccountId: 201 });
      expect(setAccountRedirect).toHaveBeenCalledExactlyOnceWith(playerUuid, { accountId: 204, note: null, expectedAccountId: 201 });
      expect(await auditRows()).toMatchObject([{
        action: 'account_redirect.update', target_id: playerUuid,
        before_json: { accountId: 201, note: 'EssentialsX legacy gov ledger' }, after_json: { accountId: 204, note: null },
      }]);
    });

    it('asks the API to remove the redirect it expects and audits what was removed', async () => {
      const playerUuid = uuid(INTERIOR);
      vi.mocked(deleteAccountRedirect).mockResolvedValue({ previous: { playerUuid, accountId: 201, note: 'EssentialsX legacy gov ledger' }, current: null });
      await removeAccountRedirect(manager, { playerUuid, expectedAccountId: 201 });
      expect(deleteAccountRedirect).toHaveBeenCalledExactlyOnceWith(playerUuid, 201);
      expect(await auditRows()).toMatchObject([{
        action: 'account_redirect.delete', target_type: 'account_redirect', target_id: playerUuid,
        before_json: { accountId: 201, note: 'EssentialsX legacy gov ledger' }, after_json: null,
      }]);
    });

    it('records nothing when the API refuses the change', async () => {
      vi.mocked(setAccountRedirect).mockRejectedValue(new Error('This redirect now points at account #204. Refresh before changing it.'));
      await expect(saveAccountRedirect(manager, { playerUuid: uuid(INTERIOR), accountId: 202, note: null, expectedAccountId: 201 }))
        .rejects.toThrow('This redirect now points at account #204.');
      expect(await auditRows()).toEqual([]);
    });
  });
});
