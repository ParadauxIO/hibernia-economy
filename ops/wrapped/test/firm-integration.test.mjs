// Business Wrapped against a real MariaDB carrying the repository's migrations.
//
//   WRAPPED_TEST_DB=1 DB_HOST=127.0.0.1 DB_PORT=3306 DB_NAME=economy_upgrade DB_USERNAME=root DB_PASSWORD=... \
//     node --test --test-concurrency=1 ops/wrapped/test/firm-integration.test.mjs
//
// One transaction, rolled back, and a refusal to run against a database that has
// players in it. It shares the schema with integration.test.mjs, so the two are
// run one after the other (--test-concurrency=1).
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, before, describe, test } from 'node:test';
import { mockAsk } from '../lib/captions.mjs';
import { FIRM_FLAG } from '../lib/firm-source.mjs';
import { recapProblem } from '../lib/recap.mjs';
import { FLAG, connect } from '../lib/source.mjs';
import { parseArgs, runBuild, runCaptions, runShow, runStatus } from '../wrapped.mjs';
import { ACME, BETA, OWNER, RIVER, TINY, WORKER, collectFirms, firmFactsOf, firmWorld, seedFirms } from './firm-world.mjs';

const enabled = process.env.WRAPPED_TEST_DB === '1';
const TODAY = '2026-12-25';
const AI_NOTE = 'Closing lines written by AI from your firm\'s totals.';
const has = (actual, expected) => assert.deepEqual(Object.fromEntries(Object.keys(expected).map((key) => [key, actual[key]])), expected);

describe('Business Wrapped against a migrated database', { skip: !enabled && 'set WRAPPED_TEST_DB=1 and DB_* to run' }, () => {
  let connection;
  let dir;
  const said = [];
  const say = (line) => said.push(line);
  const build = (...flags) => runBuild(connection, parseArgs(['build', '--firms', '--until', '2026-12-20', '--pause-ms', '0', ...flags], TODAY), say);
  const captions = (flags, deps) => runCaptions(connection, parseArgs(['captions', '--firms', ...flags], TODAY), say, deps);
  const stored = async () => {
    const [rows] = await connection.query('SELECT firm_id, edition, facts, captions, recap, built_at FROM business_wrapped ORDER BY firm_id');
    return new Map(rows.map((row) => [Number(row.firm_id), {
      ...row, facts: JSON.parse(row.facts), captions: row.captions === null ? null : JSON.parse(row.captions), recap: JSON.parse(row.recap),
    }]));
  };
  const textOf = (recap) => recap.screens.flatMap((screen) => screen.lines.map((line) => line.map((segment) => segment.t).join('')));
  const setFlag = (name, on) => connection.query('UPDATE feature_flags SET enabled = ? WHERE name = ?', [on ? 1 : 0, name]);
  const openedRows = async () => (await connection.query('SELECT COUNT(*) AS n FROM business_wrapped_opened'))[0][0].n;

  before(async () => {
    dir = mkdtempSync(join(tmpdir(), 'wrapped-firms-'));
    ({ connection } = await connect());
    const [[{ players }]] = await connection.query('SELECT COUNT(*) AS players FROM economy_players');
    assert.equal(Number(players), 0, 'this test only runs against an empty, throwaway database');
    await connection.beginTransaction();
    await seedFirms(connection, firmWorld());
  });

  after(async () => {
    await connection.rollback();
    await connection.end();
    rmSync(dir, { recursive: true, force: true });
  });

  test('the release flag is registered by the migration and off', async () => {
    const [rows] = await connection.query('SELECT enabled FROM feature_flags WHERE name = ?', [FIRM_FLAG]);
    assert.deepEqual(rows.map((r) => Number(r.enabled)), [0]);
  });

  test('a dry run reports what it would do and writes nothing', async () => {
    const result = await build();
    assert.equal(result.applied, false);
    has(result.stats, { recaps: 4, full: 3, short: 1, created: 4, changed: 0, unchanged: 0, removed: 0 });
    assert.equal((await stored()).size, 0);
    assert.ok(said.includes('5 firms that are not archived had an account linked to them during the season.'), 'neither the archived firm nor the one unlinked before the season is counted');
    assert.ok(said.some((line) => line.includes('"mysteryplugin"')), 'names the plugin key it could not classify');
    assert.ok(!said.some((line) => line.startsWith('  ""')), 'the empty plugin key is a payment to a business, not an unknown');
    assert.ok(said.some((line) => line.includes('1 eligible firms moved no money')), 'the firm with only its opening balance');
    assert.ok(said.some((line) => line.startsWith('Dry run: nothing was written')));
  });

  test('build --apply stores the figures the SQL should produce, one row per firm with a recap', async () => {
    const result = await build('--apply');
    assert.equal(result.applied, true);
    const rows = await stored();
    assert.deepEqual([...rows.keys()], [ACME, BETA, RIVER, TINY]);

    // The same world, filtered in JavaScript instead of SQL, must give identical figures.
    const expected = collectFirms(firmWorld()).firms;
    for (const [id, row] of rows) {
      assert.deepEqual(row.facts, firmFactsOf(expected, id), `figures for ${row.facts.name}`);
      assert.equal(Number(row.edition), 2026);
      assert.equal(row.captions, null);
      assert.equal(recapProblem(row.recap), null);
    }
    const acme = rows.get(ACME).facts;
    assert.deepEqual([acme.in.opening, acme.in.total, acme.in.players, acme.out.total], [20000, 22023, 12000, 4150]);
    assert.deepEqual(acme.shop, { ownSales: 2560, ownTrades: 27, customers: 3, restock: 1500, restockTrades: 6 });
    assert.deepEqual([acme.payer.name, acme.payee.name], ['Cass', 'Beta Supplies']);
    assert.deepEqual([acme.staff, acme.team], [{ paid: 3400, people: 2 }, { employees: 2, joined: 1 }]);
    assert.equal(acme.name, '<red>Acme Goods', 'a firm\'s name is stored as the player wrote it');
  });

  test('a firm build is not blocked by treasury.wrapped being on, and is blocked by business.wrapped', async () => {
    await setFlag(FLAG, true);
    const result = await build('--apply');
    has(result.stats, { created: 0, changed: 0, unchanged: 4 });
    await setFlag(FLAG, false);

    await setFlag(FIRM_FLAG, true);
    await assert.rejects(build('--apply'), /The business\.wrapped flag is switched on/);
    assert.equal((await build()).applied, false, 'a dry run is still fine');
    has(await build('--apply', '--allow-enabled'), { applied: true });
    await setFlag(FIRM_FLAG, false);
  });

  test('a second build with nothing changed rewrites nothing', async () => {
    const before = await stored();
    const result = await build('--apply');
    has(result.stats, { created: 0, changed: 0, unchanged: 4, removed: 0 });
    for (const [id, row] of await stored()) assert.equal(row.built_at, before.get(id).built_at);
  });

  test('a firm whose figures changed is rewritten, and readers who opened it stay opened', async () => {
    await connection.query('INSERT INTO business_wrapped_opened (firm_id, edition, player_uuid_bin) VALUES (?, 2026, UNHEX(?)), (?, 2026, UNHEX(?))', [ACME, OWNER, ACME, WORKER]);
    await connection.query(
      "INSERT INTO explorer_rollup_account_day (account_id, day, plugin_key, counterparty_type, inflow, txn_count) VALUES (7201, '2026-11-25', 'BusinessPlugin', 'PERSONAL', 1000.00, 1)");
    const before = await stored();
    const result = await build('--apply');
    has(result.stats, { created: 0, changed: 1, unchanged: 3, changedAfterOpening: 0 });
    const after = await stored();
    assert.equal(after.get(BETA).facts.in.players, 1600);
    assert.notEqual(after.get(BETA).built_at, before.get(BETA).built_at);
    assert.equal(after.get(ACME).built_at, before.get(ACME).built_at);

    await connection.query("INSERT INTO explorer_rollup_account_day (account_id, day, plugin_key, counterparty_type, inflow, txn_count) VALUES (7101, '2026-11-25', 'BusinessPlugin', 'PERSONAL', 10.00, 1)");
    const opened = await openedRows();
    const second = await build('--apply');
    has(second.stats, { changed: 1, changedAfterOpening: 1 });
    assert.equal(await openedRows(), opened, 'the script never writes who has opened a recap');
  });

  test('an archived firm, or one with no money moving, loses its recap', async () => {
    await connection.query('UPDATE firm SET is_archived = 1 WHERE firm_id = ?', [TINY]);
    const result = await build('--apply');
    assert.equal(result.stats.removed, 1);
    assert.deepEqual([...(await stored()).keys()], [ACME, BETA, RIVER]);
    await connection.query('UPDATE firm SET is_archived = 0 WHERE firm_id = ?', [TINY]);
    await build('--apply');
  });

  test('--exclude leaves a daily flow of a firm account out, and an entry that matches nothing stops the build', async () => {
    const file = join(dir, 'exclude.json');
    writeFileSync(file, JSON.stringify([{ account: 7101, day: '2026-10-02', plugin: 'BusinessPlugin' }]));
    const result = await build('--exclude', file);
    has(result.stats, { changed: 1 });
    assert.ok(said.some((line) => line.startsWith('Left out 1 flow for 1 firm (--exclude): $5,000.00 in, $0.00 out, 1 transactions.')));
    writeFileSync(file, JSON.stringify([{ account: 7101, day: '2026-10-02', plugin: 'nothing' }]));
    await assert.rejects(build('--exclude', file), /matched no daily flow/);
  });

  test('captions with a stand-in model writes lines for full recaps only, and the recap says a model wrote them', async () => {
    await build('--apply');
    const dry = await captions([]);
    assert.equal(dry.pending, 3, 'Acme, Beta and River Bank; the short recap is not queued');
    assert.equal(dry.tally, null);
    assert.equal((await captions(['--mock', '--sample', '2'])).pending, 3);
    for (const row of (await stored()).values()) assert.equal(row.captions, null, '--mock writes nothing');

    const { tally } = await captions(['--apply', '--concurrency', '2'], { askFor: (story, index) => mockAsk(story, index) });
    has(tally, { written: 3, failed: 0, moved: 0 });
    const rows = await stored();
    assert.equal(rows.get(TINY).captions, null);
    assert.ok(!textOf(rows.get(TINY).recap).includes(AI_NOTE));
    for (const id of [ACME, BETA, RIVER]) {
      assert.ok(rows.get(id).captions.lines.tagline, `lines for ${id}`);
      assert.equal(textOf(rows.get(id).recap).at(-1), AI_NOTE);
    }
    // A figure was filled in from the firm's own numbers.
    assert.ok(textOf(rows.get(ACME).recap).some((line) => line.includes('$2,560 came your way')));
  });

  test('captions --apply follows business.wrapped, not treasury.wrapped', async () => {
    await setFlag(FLAG, true);
    assert.equal((await captions(['--apply'], { askFor: mockAsk })).pending, 0);
    await setFlag(FLAG, false);
    await setFlag(FIRM_FLAG, true);
    await connection.query('UPDATE business_wrapped SET captions = NULL WHERE firm_id = ?', [ACME]);
    await assert.rejects(captions(['--apply'], { askFor: mockAsk }), /The business\.wrapped flag is switched on/);
    await setFlag(FIRM_FLAG, false);
  });

  test('show prints a recap by name or by id, and --json prints the documents', async () => {
    const out = [];
    await runShow(connection, parseArgs(['show', '--firm', '<red>Acme Goods'], TODAY), (line) => out.push(line));
    assert.ok(out.some((line) => line.includes('Here is your firm\'s season on the ledger, <red>Acme Goods.')));
    assert.ok(out.some((line) => line.startsWith('Edition 2026.') && line.includes('Opened by 2 readers.')));
    const byId = [];
    await runShow(connection, parseArgs(['show', '--firm', String(BETA), '--json'], TODAY), (line) => byId.push(line));
    const json = JSON.parse(byId.join('\n'));
    assert.equal(json.firm_id, BETA);
    assert.equal(json.facts.name, 'Beta Supplies');
    await assert.rejects(runShow(connection, parseArgs(['show', '--firm', 'No Such Firm'], TODAY), () => {}), /No recap is stored for firm "No Such Firm"/);
  });

  test('status reports both tables, both flags and the firm edition', async () => {
    const out = [];
    const status = await runStatus(connection, parseArgs(['status', '--until', '2026-12-20'], TODAY), (line) => out.push(line));
    assert.deepEqual(status.business.flag, { registered: true, enabled: false });
    has(status.business.editions[0], { edition: 2026, recaps: 4, withCaptions: 2 });
    assert.ok(out.some((line) => line.startsWith('Flag business.wrapped: off')));
    assert.ok(out.some((line) => line.startsWith('Edition 2026: 4 firm recaps, 2 with closing lines stored, opened by 2 readers')));
    assert.deepEqual(status.editions, [], 'nothing is stored for players');
  });
});
