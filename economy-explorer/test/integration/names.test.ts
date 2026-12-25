import { beforeAll, describe, expect, it, vi } from 'vitest';
import mysql from 'mysql2/promise';
import { sql } from 'kysely';

// Its own database: this suite adds players, firms and accounts of its own and
// the shared seed's other tests count rows.
vi.hoisted(() => {
  process.env.DB_NAME = `${process.env.DB_NAME ?? 'economy_test'}_names`;
});

import { ALICE, BOB, HAS_DB, resetDb, testDbOptions } from './db';
import { db, uuidToBin } from '@/lib/db';
import type { Viewer } from '@/lib/auth/viewer';
import { CLASH_LIMIT, findNameHolders, findTakenNames, listFirmPlayerClashes, listGovernmentFirmClashes, listGovernmentGovernmentClashes, listGovernmentPlayerClashes } from '@/lib/sql/names';
import { getNameClashes, listNameClashesForExport, loadNameClashes } from '@/lib/services/names';
import { planFixes, resolveSelection } from '@/lib/services/name-fixes';
import { namesTable } from '@/lib/tables/names';
import { parseTableState } from '@/lib/tables/core';
import { permissionsFor } from '../role-fixtures';

const hex = (n: number) => n.toString(16).padStart(32, '0');
const U = (n: number) => `${hex(n).slice(0, 8)}-${hex(n).slice(8, 12)}-${hex(n).slice(12, 16)}-${hex(n).slice(16, 20)}-${hex(n).slice(20)}`;
const TILLY = 0x9001, MARLOW = 0x9002, QUILL = 0x9003, ROOK = 0x9004, PLACEHOLDER = 0x9005, MO = 0x9006, SHERIFF = 0x9007,
  JUDGE = 0x9008, TRIPLE = 0x9009, LONG = 0x900a, TOWN = 0x900b, LONELY_PLACEHOLDER = 0x900c;
const LONG_NAME = 'a'.repeat(30);

const viewer = (permissions = permissionsFor('player', 'admin')): Extract<Viewer, { anon: false }> => ({
  anon: false, keycloakSub: 'names-suite', minecraftUuid: ALICE, minecraftName: 'Alice', linked: true,
  role: 'admin', capabilities: ['player', 'admin'], permissions,
});
const state = (qs = '') => parseTableState(new URLSearchParams(qs.includes('limit=') ? qs : `limit=200&${qs}`), namesTable);

async function exec(statement: ReturnType<typeof sql>) { await statement.execute(db); }

async function seedClashes() {
  const player = (n: number, name: string) => exec(sql`INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (${uuidToBin(U(n))}, ${name})`);
  // Placeholder: the name is the player's own hex UUID.
  await player(TILLY, 'Tilly'); await player(MARLOW, 'Marlow'); await player(QUILL, 'Quill'); await player(ROOK, 'Rook');
  await exec(sql`INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (${uuidToBin(U(PLACEHOLDER))}, ${hex(PLACEHOLDER).toUpperCase()})`);
  await player(MO, 'Mayor Mo'); await player(SHERIFF, 'Sheriff'); await player(JUDGE, 'Judge'); await player(TRIPLE, 'Triple');
  await exec(sql`INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (${uuidToBin(U(LONELY_PLACEHOLDER))}, ${hex(LONELY_PLACEHOLDER).toUpperCase()})`);
  await player(LONG, LONG_NAME); await player(TOWN, 'marlow-firm');

  const firm = (id: number, name: string, proprietor: string, archived: 0 | 1, released: 0 | 1) => exec(sql`
    INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin, is_archived, name_released)
    VALUES (${id}, ${name}, ${uuidToBin(proprietor)}, ${archived}, ${released})`);
  await firm(100, 'Tilly', U(TILLY), 0, 0);                  // same owner, active
  await firm(101, 'MARLOW', ALICE, 0, 0);                     // case differs; "Marlow-Firm" is held by a player
  await firm(102, 'Quill', BOB, 1, 0);                        // disbanded, name still reserved
  await firm(103, 'Rook', BOB, 1, 1);                         // disbanded and released: not a clash
  await firm(104, 'treasury board', BOB, 0, 0);               // against a government account
  await firm(105, 'Customs', BOB, 1, 0);                      // disbanded, against an archived government account
  await firm(106, 'Triple', BOB, 0, 0);                       // held by a player and a government account
  await firm(107, LONG_NAME, BOB, 0, 0);                      // no room for a suffix
  await firm(108, hex(PLACEHOLDER).toUpperCase(), BOB, 0, 0); // same text as a placeholder player

  const account = (id: number, type: string, owner: string, name: string, archived = 0) => exec(sql`
    INSERT INTO accounts (account_id, account_type, owner_uuid_bin, display_name, is_archived)
    VALUES (${id}, ${type}, ${uuidToBin(owner)}, ${name}, ${archived})`);
  await account(200, 'GOVERNMENT', U(0x6001), 'Treasury Board');
  await account(201, 'GOVERNMENT', U(0x6002), 'Customs', 1);
  await account(202, 'GOVERNMENT', U(MO), 'Mayor Mo');        // owned by the player: unlinked
  await account(203, 'GOVERNMENT', U(SHERIFF), 'Sheriff');    // owned by the player: linked
  await account(204, 'GOVERNMENT', BOB, 'Judge');             // owned by someone else
  await account(205, 'GOVERNMENT', U(0x6003), 'Parks');
  await account(206, 'GOVERNMENT', U(0x6004), 'PARKS');
  await account(207, 'GOVERNMENT', U(0x6005), 'parks', 1);
  await account(208, 'GOVERNMENT', U(0x6006), 'Triple');
  // Labels that are not in the namespace.
  await account(300, 'PERSONAL', U(TILLY), 'Tilly');
  await account(301, 'BUSINESS', U(0x6007), 'Marlow');
  await account(302, 'SYSTEM', U(0x6008), 'Quill');
  await account(303, 'BUSINESS', U(0x6009), 'Treasury Board');
  await account(304, 'BUSINESS', U(0x600a), 'Acme Business Two');
  await account(305, 'PERSONAL', U(0x600b), 'Wallet Label');
  await account(306, 'SYSTEM', U(0x600c), 'System Label');
  await exec(sql`INSERT INTO account_redirects (redirect_uuid_bin, account_id) VALUES (${uuidToBin(U(SHERIFF))}, 203)`);
  // Another player's redirect to a different account is not a link to 202.
  await exec(sql`INSERT INTO account_redirects (redirect_uuid_bin, account_id) VALUES (${uuidToBin(U(JUDGE))}, 202)`);

  // Firm 100: two live accounts and one removed; shops: one active, one destroyed.
  await exec(sql`INSERT INTO firm_accounts (firm_id, account_id, removed_at) VALUES (100, 301, NULL), (100, 303, NULL), (100, 304, NOW())`);
  await exec(sql`INSERT INTO chestshop_shop (world, sign_x, sign_y, sign_z, material, item_key, item_name, batch_qty, shop_firm_id, active)
    VALUES ('w', 1, 1, 1, 'DIAMOND', 'DIAMOND', 'Diamond', 1, 100, 1), ('w', 2, 1, 1, 'DIAMOND', 'DIAMOND', 'Diamond', 1, 100, 0)`);
}

describe.runIf(HAS_DB)('name clashes against the real schema', () => {
  beforeAll(async () => {
    const { database, ...server } = testDbOptions();
    const admin = await mysql.createConnection(server);
    try { await admin.query(`CREATE DATABASE IF NOT EXISTS \`${database}\``); }
    finally { await admin.end(); }
    await resetDb();
    await seedClashes();
  });

  const all = async () => (await getNameClashes(viewer(), state())).rows;
  const brief = (rows: Awaited<ReturnType<typeof all>>) => rows.map((r) => [r.kind, r.name, r.action, r.suggestedName, r.firm?.id ?? null, r.government?.id ?? null, r.otherGovernment?.id ?? null, r.player?.name ?? null]);

  it('lists exactly the clashing pairs, one row per pair, sorted by name', async () => {
    expect(brief(await all())).toEqual([
      ['firm-player', LONG_NAME, 'rename-firm', null, 107, null, null, LONG_NAME],
      ['government-firm', 'Customs', 'release-name', null, 105, 201, null, null],
      ['government-player', 'Judge', 'review', null, null, 204, null, 'Judge'],
      ['firm-player', 'MARLOW', 'rename-firm', 'MARLOW-Firm-101', 101, null, null, 'Marlow'],
      ['government-player', 'Mayor Mo', 'link-identity', null, null, 202, null, 'Mayor Mo'],
      ['government-government', 'Parks', 'review', null, null, 205, 206, null],
      ['government-government', 'Parks', 'review', null, null, 205, 207, null],
      ['government-government', 'PARKS', 'review', null, null, 206, 207, null],
      ['firm-player', 'Quill', 'release-name', null, 102, null, null, 'Quill'],
      ['government-player', 'Sheriff', 'link-identity', null, null, 203, null, 'Sheriff'],
      ['firm-player', 'Tilly', 'rename-firm', 'Tilly-Firm', 100, null, null, 'Tilly'],
      ['government-firm', 'Treasury Board', 'rename-firm', 'treasury board-Firm', 104, 200, null, null],
      ['firm-player', 'Triple', 'rename-firm', 'Triple-Firm', 106, null, null, 'Triple'],
      ['government-firm', 'Triple', 'rename-firm', 'Triple-Firm', 106, 208, null, null],
      ['government-player', 'Triple', 'review', null, null, 208, null, 'Triple'],
    ]);
  });

  it('gives every row a distinct, stable key', async () => {
    const keys = (await all()).map((r) => r.key);
    expect(new Set(keys).size).toBe(keys.length);
    expect(keys).toEqual((await all()).map((r) => r.key));
  });

  it('does not report released names, placeholders or non-namespace account labels', async () => {
    const names = (await all()).map((r) => r.name.toLowerCase());
    expect(names).not.toContain('rook');
    expect(names).not.toContain(hex(PLACEHOLDER));
    // PERSONAL "Tilly", BUSINESS "Marlow"/"Treasury Board" and SYSTEM "Quill" add no rows of their own.
    const rows = await all();
    expect(rows.filter((r) => r.government && [300, 301, 302, 303].includes(r.government.id))).toEqual([]);
    expect(rows.filter((r) => r.name === 'Tilly')).toHaveLength(1);
    expect(rows.filter((r) => r.name === 'Quill')).toHaveLength(1);
    // Nothing in the namespace holds these: a released firm's old name is taken by its player,
    // but a placeholder's hex name and a BUSINESS label are free.
    expect(await findTakenNames([hex(LONELY_PLACEHOLDER).toUpperCase(), 'Acme Business Two', 'Wallet Label', 'System Label'])).toEqual(new Set());
    expect(await findTakenNames(['Rook', hex(PLACEHOLDER).toUpperCase()])).toEqual(new Set(['Rook', hex(PLACEHOLDER).toUpperCase()]));
  });

  it('matches names case-insensitively and reports the firm side as the firm holds it', async () => {
    const marlow = (await all()).find((r) => r.firm?.id === 101)!;
    expect(marlow.name).toBe('MARLOW');
    expect(marlow.player).toEqual({ uuid: U(MARLOW), name: 'Marlow' });
    expect(await findTakenNames(['MARLOW-FIRM', 'marlow-firm-1', 'Marlow-Firm'])).toEqual(new Set(['MARLOW-FIRM', 'Marlow-Firm']));
  });

  it('says who holds each name, with the same rules as the clash queries', async () => {
    const holders = await findNameHolders([
      'Tilly', 'MARLOW-FIRM', 'Quill', 'Rook', 'Treasury Board', 'Triple', 'Acme Business Two', hex(LONELY_PLACEHOLDER).toUpperCase(), hex(PLACEHOLDER).toUpperCase(), 'Nobody At All',
    ]);
    // A player, and the firm that reserves the same name.
    expect(holders.get('Tilly')).toEqual([{ kind: 'player', uuid: U(TILLY), name: 'Tilly' }, { kind: 'firm', id: 100 }]);
    // Compared case-insensitively, and reported under the name as asked.
    expect(holders.get('MARLOW-FIRM')).toEqual([{ kind: 'player', uuid: U(TOWN), name: 'marlow-firm' }]);
    expect(holders.get('Quill')).toEqual([{ kind: 'player', uuid: U(QUILL), name: 'Quill' }, { kind: 'firm', id: 102 }]);
    // A released firm's name is not held by the firm, only by the player.
    expect(holders.get('Rook')).toEqual([{ kind: 'player', uuid: U(ROOK), name: 'Rook' }]);
    // A government account counts, a BUSINESS label of the same name does not.
    expect(holders.get('Treasury Board')).toEqual([{ kind: 'firm', id: 104 }, { kind: 'government', id: 200 }]);
    expect(holders.get('Triple')).toEqual([{ kind: 'player', uuid: U(TRIPLE), name: 'Triple' }, { kind: 'firm', id: 106 }, { kind: 'government', id: 208 }]);
    // Free: a BUSINESS label, a placeholder player's hex name nobody else holds, and a name nobody uses.
    expect(holders.has('Acme Business Two')).toBe(false);
    expect(holders.has(hex(LONELY_PLACEHOLDER).toUpperCase())).toBe(false);
    expect(holders.has('Nobody At All')).toBe(false);
    // ... but a firm that reserves the placeholder's text does hold it.
    expect(holders.get(hex(PLACEHOLDER).toUpperCase())).toEqual([{ kind: 'firm', id: 108 }]);
    expect(await findNameHolders([])).toEqual(new Map());
    // Agrees with findTakenNames about what is taken.
    const asked = ['Tilly', 'Rook', 'Acme Business Two', 'Nobody At All'];
    expect([...(await findNameHolders(asked)).keys()].sort()).toEqual([...(await findTakenNames(asked))].sort());
  });

  it('plans fixes from the real report: renames, releases, and what has to be skipped', async () => {
    const { clashes } = await loadNameClashes();
    const plan = async (requests: Parameters<typeof planFixes>[1]) => planFixes(clashes, requests);

    const renames = await plan([{ firmId: 100, action: 'rename-firm' }, { firmId: 101, action: 'rename-firm' }, { firmId: 107, action: 'rename-firm' }]);
    expect(renames.fixes).toEqual([
      { firmId: 100, firmName: 'Tilly', action: 'rename-firm', newName: 'Tilly-Firm' },
      { firmId: 101, firmName: 'MARLOW', action: 'rename-firm', newName: 'MARLOW-Firm-101' },
    ]);
    expect(renames.skipped).toEqual([expect.objectContaining({ firmId: 107, reason: 'no-suggestion' })]);

    // A typed name is checked against the namespace, naming what holds it.
    const typed = await plan([{ firmId: 100, action: 'rename-firm', newName: 'Treasury Board' }, { firmId: 101, action: 'rename-firm', newName: 'Marlow-Firm' }, { firmId: 107, action: 'rename-firm', newName: 'Longhand' }]);
    expect(typed.skipped).toEqual([
      expect.objectContaining({ firmId: 100, reason: 'name-taken', message: expect.stringContaining('firm #104') }),
      expect.objectContaining({ firmId: 101, reason: 'name-taken', message: expect.stringContaining('a player (marlow-firm)') }),
    ]);
    expect(typed.fixes).toEqual([{ firmId: 107, firmName: LONG_NAME, action: 'rename-firm', newName: 'Longhand' }]);

    const releases = await plan([{ firmId: 102, action: 'release-name' }, { firmId: 105, action: 'release-name' }, { firmId: 100, action: 'release-name' }]);
    expect(releases.fixes.map((f) => f.firmId)).toEqual([102, 105]);
    expect(releases.skipped).toEqual([expect.objectContaining({ firmId: 100, reason: 'state-changed' })]);
    expect(resolveSelection(clashes, { kind: 'bulk', action: 'release-name', query: '' })).toMatchObject({ matching: 2 });
  });

  it('adds proprietor, created date, live accounts and active shops to firm rows', async () => {
    const tilly = (await all()).find((r) => r.firm?.id === 100)!;
    expect(tilly.sameOwner).toBe(true);
    expect(tilly.firm).toMatchObject({ proprietorUuid: U(TILLY), proprietorName: 'Tilly', liveAccounts: 2, activeShops: 1, archived: false });
    expect(tilly.firm?.createdAt).toBeInstanceOf(Date);
    const marlow = (await all()).find((r) => r.firm?.id === 101)!;
    expect(marlow.sameOwner).toBe(false);
    expect(marlow.firm).toMatchObject({ proprietorUuid: ALICE, proprietorName: 'Alice', liveAccounts: 0, activeShops: 0 });
    expect((await all()).find((r) => r.firm?.id === 102)!.firm?.archived).toBe(true);
  });

  it('tells a linked government and player pair from an unlinked one, and checks the owner', async () => {
    const rows = await all();
    const byAccount = (id: number) => rows.find((r) => r.kind === 'government-player' && r.government?.id === id)!;
    expect(byAccount(203)).toMatchObject({ linked: true, ownerIsPlayer: true, action: 'link-identity' });
    expect(byAccount(202)).toMatchObject({ linked: false, ownerIsPlayer: true, action: 'link-identity' });
    expect(byAccount(204)).toMatchObject({ linked: false, ownerIsPlayer: false, action: 'review' });
    expect(rows.find((r) => r.kind === 'firm-player')!.linked).toBeNull();
  });

  it('shows archived state for government accounts and disbanded firms', async () => {
    const rows = await all();
    expect(rows.find((r) => r.name === 'Customs')).toMatchObject({ government: { id: 201, archived: true }, firm: { id: 105, archived: true } });
    expect(rows.find((r) => r.otherGovernment?.id === 207)!.otherGovernment!.archived).toBe(true);
  });

  it('runs each clash query on its own with plain column joins', async () => {
    expect((await listFirmPlayerClashes()).rows.map((r) => r.firmId)).toEqual([100, 101, 102, 106, 107]);
    expect((await listGovernmentFirmClashes()).rows.map((r) => [r.accountId, r.firmId])).toEqual([[200, 104], [201, 105], [208, 106]]);
    expect((await listGovernmentPlayerClashes()).rows.map((r) => r.accountId)).toEqual([202, 203, 204, 208]);
    expect((await listGovernmentGovernmentClashes()).rows.map((r) => [r.accountId, r.otherId])).toEqual([[205, 206], [205, 207], [206, 207]]);
    expect((await listFirmPlayerClashes()).truncated).toBe(false);
  });

  it('filters, searches and pages in memory', async () => {
    const names = async (qs: string) => (await getNameClashes(viewer(), state(qs))).rows.map((r) => `${r.kind}:${r.name}`);
    expect(await names('f=action:in:release-name')).toEqual(['government-firm:Customs', 'firm-player:Quill']);
    expect(await names('f=owner:in:same')).toEqual(['firm-player:Tilly']);
    expect(await names('f=firm:in:disbanded&f=kind:in:firm-player')).toEqual(['firm-player:Quill']);
    expect(await names('q=parks&f=kind:in:government-government')).toHaveLength(3);
    const page = await getNameClashes(viewer(), state('limit=4&page=2'));
    expect(page).toMatchObject({ total: 15, all: 15, page: 2, counts: { 'rename-firm': 6, 'release-name': 2, 'link-identity': 2, review: 5 }, truncated: [] });
    expect(page.rows).toHaveLength(4);
    const exported = await listNameClashesForExport(viewer(), state(), 10, 100);
    expect(exported.rows).toHaveLength(5);
    expect(exported.next).toBeNull();
  });

  it('stops listing a linked government and player pair once the player has no name', async () => {
    // What treasury-rest-api's retire-player-name endpoint does to the player: the
    // placeholder is the name Treasury uses for a player with no name on record.
    const key = `government-player:203:${U(SHERIFF)}`;
    const find = async () => (await all()).find((r) => r.key === key);
    expect(await find()).toMatchObject({ kind: 'government-player', action: 'link-identity', linked: true, government: { id: 203 }, player: { uuid: U(SHERIFF), name: 'Sheriff' } });
    const before = await sql<{ name: string; lastSeen: Date }>`SELECT current_name AS name, last_seen AS lastSeen FROM economy_players WHERE player_uuid_bin = ${uuidToBin(U(SHERIFF))}`.execute(db);
    try {
      await exec(sql`UPDATE economy_players SET current_name = HEX(player_uuid_bin), last_seen = last_seen WHERE player_uuid_bin = ${uuidToBin(U(SHERIFF))}`);
      expect(await find()).toBeUndefined();
      // Only that pair left: the unlinked pair, the redirect itself and the other rows are as they were.
      expect((await all()).map((r) => r.key)).toHaveLength(14);
      const redirect = await sql<{ accountId: number }>`SELECT account_id AS accountId FROM account_redirects WHERE redirect_uuid_bin = ${uuidToBin(U(SHERIFF))}`.execute(db);
      expect(redirect.rows).toEqual([{ accountId: 203 }]);
    } finally {
      await exec(sql`UPDATE economy_players SET current_name = ${before.rows[0]!.name}, last_seen = ${before.rows[0]!.lastSeen} WHERE player_uuid_bin = ${uuidToBin(U(SHERIFF))}`);
    }
    expect(await find()).toBeDefined();
  });

  it('refuses a viewer without both permissions', async () => {
    const withoutAccounts = permissionsFor('player', 'admin').filter((p) => p !== 'account.admin.read');
    const withoutFirms = permissionsFor('player', 'admin').filter((p) => p !== 'firm.admin.read');
    await expect(getNameClashes(viewer(withoutAccounts), state())).rejects.toThrow();
    await expect(getNameClashes(viewer(withoutFirms), state())).rejects.toThrow();
    await expect(getNameClashes(viewer(permissionsFor('player')), state())).rejects.toThrow();
    await expect(listNameClashesForExport(viewer(withoutFirms), state(), 0, 10)).rejects.toThrow();
  });

  it('caps each query and says so', () => {
    expect(CLASH_LIMIT).toBe(1000);
  });
});
