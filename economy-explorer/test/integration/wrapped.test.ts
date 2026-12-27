import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import mysql from 'mysql2/promise';
import { sql } from 'kysely';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

// /admin/wrapped against a real MariaDB built from the Flyway migrations. The
// suite owns its database (DB_NAME + '_wrapped') because sql.test.ts resets the
// shared one.
vi.hoisted(() => {
  process.env.DB_NAME = `${process.env.DB_NAME ?? 'economy_test'}_wrapped`;
});
vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('next/headers', () => ({ headers: async () => new Headers() }));

import { HAS_DB, resetDb, testDbOptions, uuid, ALICE } from './db';
import { permissionsFor } from '../role-fixtures';
import { db } from '@/lib/db';
import type { Viewer } from '@/lib/auth/viewer';
import type { Permission } from '@/lib/auth/policy';
import { getWrappedDetail, getWrappedIndex } from '@/lib/services/wrapped';
import { assertDisposableDb } from './disposableDb';

const d = HAS_DB ? describe : describe.skip;

type SignedIn = Extract<Viewer, { anon: false }>;
const viewer = (permissions: readonly Permission[]): SignedIn => ({
  anon: false, keycloakSub: 'wrapped-test', minecraftUuid: ALICE, minecraftName: 'Alice',
  linked: true, role: 'admin', capabilities: ['player', 'admin'], permissions,
});
const admin = viewer(permissionsFor('admin'));
const query = { edition: null, q: '', sort: 'name', desc: false, page: 1 } as const;

// Real recaps from ops/wrapped, the file Treasury's contract test reads.
const samples = (JSON.parse(readFileSync(resolve(process.cwd(), '../treasury/src/test/resources/wrapped/recap-samples.json'), 'utf8')) as
  { samples: { name: string; recap: unknown }[] }).samples;
const sample = (prefix: string) => JSON.stringify(samples.find((s) => s.name.startsWith(prefix))?.recap);

const ADA = '0000000000000000000000000000B001';
const BRAM = '0000000000000000000000000000B002';
const CLEO = '0000000000000000000000000000B003';
const NAMELESS = '0000000000000000000000000000B004'; // no economy_players row: the name comes from the stored figures
const OLD = '0000000000000000000000000000B005'; // an earlier edition only

const facts = (name: string, days: number, txns: number) => JSON.stringify({ name, days, txns, season: { edition: 2026, fullStoryDays: 14 } });

async function seed() {
  await sql`INSERT INTO economy_players (player_uuid_bin, current_name) VALUES
    (UNHEX(${ADA}), 'Ada'), (UNHEX(${BRAM}), 'bramble'), (UNHEX(${CLEO}), 'Cleo_Under'), (UNHEX(${OLD}), 'Olden')`.execute(db);
  await sql`INSERT INTO treasury_wrapped (player_uuid_bin, edition, account_id, facts, captions, recap, built_at, opened_at) VALUES
    (UNHEX(${ADA}), 2026, 1, ${facts('Ada', 45, 128)}, NULL, ${sample('Ada')}, '2026-12-20 10:00:00', '2026-12-26 09:00:00'),
    (UNHEX(${BRAM}), 2026, 2, ${facts('bramble', 61, 151)}, '{"tagline":"x"}', ${sample('Bram: full recap, closing lines from a model')}, '2026-12-21 10:00:00', NULL),
    (UNHEX(${CLEO}), 2026, 3, ${facts('Cleo_Under', 3, 9)}, NULL, ${sample('Cleo')}, '2026-12-22 10:00:00', NULL),
    (UNHEX(${NAMELESS}), 2026, 4, ${facts('Ghost', 20, 40)}, NULL, ${sample('Shop')}, '2026-12-23 10:00:00', NULL),
    (UNHEX(${OLD}), 2025, 5, ${facts('Olden', 30, 70)}, NULL, ${sample('Bram: full recap, fixed')}, '2025-12-20 10:00:00', NULL)`.execute(db);
}

d('Treasury Wrapped staff page against migrated MariaDB', () => {
  beforeAll(async () => {
    assertDisposableDb();
    const options = testDbOptions();
    delete options.database;
    const connection = await mysql.createConnection(options);
    await connection.query(`CREATE DATABASE IF NOT EXISTS \`${process.env.DB_NAME}\``);
    await connection.end();
    await resetDb();
    await seed();
  }, 60_000);
  beforeEach(async () => {
    const { getViewer } = await import('@/lib/auth/viewer');
    vi.mocked(getViewer).mockResolvedValue(admin);
    await sql`DELETE FROM explorer_audit`.execute(db);
  });
  afterAll(async () => { await db.destroy(); });

  it('V77 grants wrapped.read to the admin role and to no other role', async () => {
    const granted = await sql<{ role_key: string }>`SELECT role_key FROM explorer_role_permission WHERE permission = 'wrapped.read'`.execute(db);
    expect(granted.rows).toEqual([{ role_key: 'admin' }]);
  });

  it('summarises the newest edition: full and short, closing lines, opened and personas', async () => {
    const { edition, summary, editions } = await getWrappedIndex(admin, query);
    expect(edition).toBe(2026);
    expect(editions).toEqual([{ edition: 2026, recaps: 4 }, { edition: 2025, recaps: 1 }]);
    expect(summary).toEqual({
      total: 4, short: 1, full: 3, withCaptions: 1, opened: 1,
      personas: [
        { persona: 'Market Mogul', recaps: 1 }, { persona: 'Model Employee', recaps: 1 },
        { persona: 'New Arrival', recaps: 1 }, { persona: 'The Minimalist', recaps: 1 },
      ],
    });
  });

  it('lists a page by name with the persona, kind, closing lines and dates', async () => {
    const { rows, total } = await getWrappedIndex(admin, query);
    expect(total).toBe(4);
    // economy_players names sort first as NULL for the nameless row, which has none to sort by.
    expect(rows.map((r) => r.name)).toEqual(['Ghost', 'Ada', 'bramble', 'Cleo_Under']);
    expect(rows[0]).toMatchObject({ uuid: uuid(NAMELESS), nameKnown: false, persona: 'The Minimalist', short: false, transactions: 40 });
    expect(rows[1]).toEqual({
      uuid: uuid(ADA), name: 'Ada', nameKnown: true, persona: 'Market Mogul', short: false, transactions: 128, hasCaptions: false,
      builtAt: new Date('2026-12-20T10:00:00Z'), openedAt: new Date('2026-12-26T09:00:00Z'),
    });
    expect(rows[2]).toMatchObject({ name: 'bramble', hasCaptions: true, openedAt: null });
    expect(rows[3]).toMatchObject({ name: 'Cleo_Under', short: true, persona: 'New Arrival' });
  });

  it('searches names anywhere in the name, in any case, and by exact UUID', async () => {
    expect((await getWrappedIndex(admin, { ...query, q: 'BRAM' })).rows.map((r) => r.name)).toEqual(['bramble']);
    expect((await getWrappedIndex(admin, { ...query, q: 'under' })).rows.map((r) => r.name)).toEqual(['Cleo_Under']);
    expect((await getWrappedIndex(admin, { ...query, q: uuid(ADA).toUpperCase() })).rows.map((r) => r.name)).toEqual(['Ada']);
    const none = await getWrappedIndex(admin, { ...query, q: 'zzz' });
    expect(none.total).toBe(0);
    expect(none.rows).toEqual([]);
  });

  it('treats LIKE wildcards in the search as text', async () => {
    expect((await getWrappedIndex(admin, { ...query, q: '%' })).total).toBe(0);
    expect((await getWrappedIndex(admin, { ...query, q: '_' })).rows.map((r) => r.name)).toEqual(['Cleo_Under']);
  });

  it('sorts by built and opened time in either direction, and pages', async () => {
    const built = await getWrappedIndex(admin, { ...query, sort: 'built', desc: true });
    expect(built.rows.map((r) => r.name)).toEqual(['Ghost', 'Cleo_Under', 'bramble', 'Ada']);
    const opened = await getWrappedIndex(admin, { ...query, sort: 'opened', desc: true });
    expect(opened.rows[0]?.name).toBe('Ada');
    const beyond = await getWrappedIndex(admin, { ...query, page: 2 });
    expect(beyond.rows).toEqual([]);
    expect(beyond.total).toBe(4);
  });

  it('reads another edition on request', async () => {
    const old = await getWrappedIndex(admin, { ...query, edition: 2025 });
    expect(old.edition).toBe(2025);
    expect(old.rows.map((r) => r.name)).toEqual(['Olden']);
  });

  it('reads one recap with its documents, and nothing for another edition', async () => {
    const detail = await getWrappedDetail(admin, uuid(BRAM), 2026);
    expect(detail?.row).toMatchObject({ name: 'bramble', accountId: 2, openedAt: null });
    expect(typeof detail?.row.recap).toBe('string'); // the driver parses JSON-checked columns; the service hands back text
    expect(detail?.recap?.screens.at(-1)?.title).toBe('Model Employee');
    expect(detail?.rawCaptions).toContain('"tagline": "x"');
    expect(await getWrappedDetail(admin, uuid(BRAM), 2025)).toBeNull();
    const nameless = await getWrappedDetail(admin, uuid(NAMELESS), 2026);
    expect(nameless?.row.name).toBe('Ghost');
  });

  it('writes nothing to treasury_wrapped, and audits each view', async () => {
    const before = await sql<{ n: string }>`SELECT MD5(GROUP_CONCAT(CONCAT(player_uuid_bin, edition, facts, recap, IFNULL(opened_at, '')) ORDER BY player_uuid_bin, edition)) AS n FROM treasury_wrapped`.execute(db);
    await getWrappedIndex(admin, query);
    await getWrappedDetail(admin, uuid(ADA), 2026);
    const after = await sql<{ n: string }>`SELECT MD5(GROUP_CONCAT(CONCAT(player_uuid_bin, edition, facts, recap, IFNULL(opened_at, '')) ORDER BY player_uuid_bin, edition)) AS n FROM treasury_wrapped`.execute(db);
    expect(after.rows[0]?.n).toBe(before.rows[0]?.n);
    const audit = await sql<{ target_type: string; target_id: string | null }>`SELECT target_type, target_id FROM explorer_audit ORDER BY audit_id`.execute(db);
    expect(audit.rows).toEqual([{ target_type: 'global', target_id: null }, { target_type: 'player', target_id: uuid(ADA) }]);
  });

  it('refuses a viewer without wrapped.read', async () => {
    await expect(getWrappedIndex(viewer(permissionsFor('moderator')), query)).rejects.toThrow();
  });
});
