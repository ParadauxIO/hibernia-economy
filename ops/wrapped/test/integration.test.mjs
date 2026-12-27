// The script against a real MariaDB carrying the repository's migrations.
//
//   WRAPPED_TEST_DB=1 DB_HOST=127.0.0.1 DB_PORT=3306 DB_NAME=economy_upgrade DB_USERNAME=root DB_PASSWORD=... \
//     node --test ops/wrapped/test/integration.test.mjs
//
// It needs `npm ci` in economy-explorer for the driver. Everything happens in
// one transaction that is rolled back, and it refuses a database that already
// has players in it, so it cannot leave anything behind or run against real data.
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, before, describe, test } from 'node:test';
import { planBuild } from '../lib/build.mjs';
import { NO_USAGE, mockAsk } from '../lib/captions.mjs';
import { hexToUuid } from '../lib/format.mjs';
import { recapProblem } from '../lib/recap.mjs';
import { FLAG, connect } from '../lib/source.mjs';
import { parseArgs, runBuild, runCaptions, runShow, runStatus } from '../wrapped.mjs';
import { ADA, BRAM, CLEO, EDGE, SHOP, collect, factsOf, seed, world } from './world.mjs';

const enabled = process.env.WRAPPED_TEST_DB === '1';
const TODAY = '2026-12-25';
const AI_NOTE = 'Closing lines written by AI from your totals.';

/** Asserts the listed keys only: the counts a test is about, whatever else the result carries. */
const has = (actual, expected) => assert.deepEqual(Object.fromEntries(Object.keys(expected).map((key) => [key, actual[key]])), expected);

describe('against a migrated database', { skip: !enabled && 'set WRAPPED_TEST_DB=1 and DB_* to run' }, () => {
  let connection;
  const said = [];
  const say = (line) => said.push(line);
  const buildWith = (deps, ...flags) => runBuild(connection, parseArgs(['build', '--until', '2026-12-20', '--pause-ms', '0', ...flags], TODAY), say, deps);
  const build = (...flags) => buildWith({}, ...flags);
  const captions = (flags, deps) => runCaptions(connection, parseArgs(['captions', ...flags], TODAY), say, deps);
  const stored = async () => {
    const [rows] = await connection.query(
      `SELECT LOWER(HEX(player_uuid_bin)) AS uuid, edition, account_id, facts, captions, recap, built_at, opened_at
         FROM treasury_wrapped ORDER BY player_uuid_bin`);
    return new Map(rows.map((row) => [row.uuid, {
      ...row, facts: JSON.parse(row.facts), captions: row.captions === null ? null : JSON.parse(row.captions), recap: JSON.parse(row.recap),
    }]));
  };
  const textOf = (recap) => recap.screens.flatMap((screen) => screen.lines.map((line) => line.map((segment) => segment.t).join('')));
  const setFlag = (on) => connection.query('UPDATE feature_flags SET enabled = ? WHERE name = ?', [on ? 1 : 0, FLAG]);

  before(async () => {
    ({ connection } = await connect());
    const [[{ players }]] = await connection.query('SELECT COUNT(*) AS players FROM economy_players');
    assert.equal(Number(players), 0, 'this test only runs against an empty, throwaway database');
    await connection.beginTransaction();
    await seed(connection, world());
  });

  after(async () => {
    await connection.rollback();
    await connection.end();
  });

  test('a dry run reports what it would do and writes nothing', async () => {
    const result = await build();
    assert.equal(result.applied, false);
    assert.deepEqual(result.season, { edition: 2026, from: '2026-03-01', until: '2026-12-20', eligibleDays: 90, fullStoryDays: 7 });
    has(result.stats, { recaps: 5, full: 3, short: 2, created: 5, changed: 0, unchanged: 0, removed: 0 });
    assert.equal((await stored()).size, 0);
    assert.ok(said.some((line) => line.includes('The ledger starts on 2026-03-01')), 'says the season was moved up to where the ledger starts');
    assert.ok(said.some((line) => line.includes('"mysteryplugin"')), 'names the plugin key it could not classify');
    assert.ok(said.includes('7 players with a personal account were seen in the last 90 days.'));
    assert.ok(said.some((line) => line.startsWith('1 further player has no name on record and is left out')), 'the account nobody has logged in on');
    assert.equal(result.failed, 0);
    assert.ok(said.some((line) => line.startsWith('Dry run: nothing was written')));
  });

  test('build --apply stores the figures the SQL should produce, one row per player with a recap', async () => {
    const result = await build('--apply');
    assert.equal(result.applied, true);
    const rows = await stored();
    assert.deepEqual([...rows.keys()], [ADA, BRAM, CLEO, SHOP, EDGE]);

    // The same world, filtered in JavaScript instead of SQL, must give identical figures.
    const expected = collect(world()).players;
    for (const [uuid, row] of rows) {
      assert.deepEqual(row.facts, factsOf(expected, uuid), `figures for ${row.facts.name}`);
      assert.equal(Number(row.account_id), row.facts.accountId);
      assert.equal(Number(row.edition), 2026);
      assert.equal(row.captions, null);
      assert.equal(row.opened_at, null);
      assert.equal(recapProblem(row.recap), null);
    }

    // Anchors worked out by hand from world.mjs.
    const bram = rows.get(BRAM).facts;
    assert.deepEqual(bram.fines, { count: 2, total: 600 }, 'the revoked fine and the fines outside the season are left out');
    assert.equal(bram.taxes, 575, 'tax is net of the refund');
    assert.deepEqual([bram.shop.spend, bram.shop.spendTrades], [11740, 28], 'sales on the days either side of the season are left out');
    assert.equal(bram.items.bought, null, 'his biggest buy was a custom item, so no item is named');
    assert.equal(bram.partners, 3, 'the government is not a trading partner');
    const ada = rows.get(ADA).facts;
    assert.deepEqual([ada.shop.ownSales, ada.shop.ownTrades, ada.shop.supplied], [2560, 27, 600]);
    assert.deepEqual(ada.payee, { name: 'Old Depot', kind: 'BUSINESS' }, 'her own firm is skipped; the unlinked account is named without its suffix');
    assert.equal(ada.in.opening, 12000);
    assert.equal(ada.in.total, 10507, 'the opening balance and the February row are not income');
    const shop = rows.get(SHOP).facts;
    assert.equal(shop.payer, null, 'the account that paid Shop the most has no name to show, and the runner-up is not named in its place');
    assert.equal(shop.partners, 3);
  });

  test('a firm name written by a player reaches the recap as literal text', async () => {
    const recap = (await stored()).get(BRAM).recap;
    const people = recap.screens.find((screen) => screen.title === 'People');
    assert.ok(people.lines.some((line) => line.some((segment) => segment.t === '<red>Acme')));
  });

  test('a second build with nothing changed rewrites nothing', async () => {
    const before = await stored();
    const result = await build('--apply');
    has(result.stats, { created: 0, changed: 0, unchanged: 5, removed: 0 });
    const after = await stored();
    for (const [uuid, row] of after) assert.equal(row.built_at, before.get(uuid).built_at);
  });

  test('a recap that cannot be built is reported and skipped, and the rest of the edition is still written', async () => {
    // Nothing the database can hold makes a recap impossible to build, so one player's figures are broken on the way to the planner.
    const plan = (players, existing) => planBuild(players.map((facts) => (facts.uuid === EDGE ? { ...facts, in: null } : facts)), existing);
    await connection.query('DELETE FROM treasury_wrapped WHERE player_uuid_bin = UNHEX(?)', [CLEO]);
    const before = await stored();
    const from = said.length;
    const result = await buildWith({ plan }, '--apply');
    assert.equal(result.failed, 1);
    has(result.stats, { failed: 1, recaps: 4, created: 1, unchanged: 3, removed: 0 });
    const after = await stored();
    assert.deepEqual([...after.keys()], [ADA, BRAM, CLEO, SHOP, EDGE], 'Cleo is written; Edge is neither rewritten nor removed');
    assert.deepEqual(after.get(EDGE), before.get(EDGE));
    const report = said.slice(from);
    assert.ok(report.some((line) => line.startsWith('1 recap could not be built.')));
    assert.ok(report.some((line) => line.startsWith(`  ${hexToUuid(EDGE)}: `)), 'says which player');
    assert.equal(report.at(-1), 'Stored: 1 written, 0 removed. Edition 2026 now holds 5 recaps.');
  });

  test('a player whose figures changed is rewritten, and stays opened', async () => {
    await connection.query("UPDATE treasury_wrapped SET opened_at = '2026-12-31 10:00:00.000' WHERE player_uuid_bin IN (UNHEX(?), UNHEX(?))", [ADA, BRAM]);
    await connection.query(
      "INSERT INTO explorer_rollup_account_day (account_id, day, plugin_key, counterparty_type, inflow, txn_count) VALUES (9001, '2026-11-20', 'essentials', 'PERSONAL', 1000.00, 1)");
    const before = await stored();
    const result = await build('--apply');
    has(result.stats, { created: 0, changed: 1, unchanged: 4, changedAfterOpening: 1 });
    const after = await stored();
    assert.equal(after.get(ADA).facts.in.total, 11507);
    assert.equal(after.get(ADA).opened_at, '2026-12-31 10:00:00.000');
    assert.notEqual(after.get(ADA).built_at, before.get(ADA).built_at);
    assert.equal(after.get(BRAM).built_at, before.get(BRAM).built_at);
  });

  test('a player who is no longer eligible loses their recap', async () => {
    await connection.query("UPDATE economy_players SET last_seen = '2026-09-01 00:00:00' WHERE player_uuid_bin = UNHEX(?)", [CLEO]);
    const result = await build('--apply');
    assert.equal(result.stats.removed, 1);
    assert.deepEqual([...(await stored()).keys()], [ADA, BRAM, SHOP, EDGE]);
  });

  test('captions stores checked lines, retries a rejected one, and never sends a player whose name is in the brief', async () => {
    const dry = await captions([]);
    assert.equal(dry.pending, 3, 'Ada, Bram and Shop; the short recap is not queued');
    assert.equal(dry.tally, null);

    const before = await stored();
    const asked = [];
    const askFor = (story, index) => {
      const ask = mockAsk(story, index);
      return (serialised) => {
        asked.push(serialised);
        return ask(serialised);
      };
    };
    const { tally } = await captions(['--apply', '--concurrency', '2', '--sample', '3'], { askFor });
    has(tally, { written: 3, unsendable: 1, failed: 0, moved: 0, retried: 2 });

    const after = await stored();
    // Ada's tagline had a digit in both attempts, so it is the fixed line; the other two lines are the model's.
    const ada = after.get(ADA);
    assert.deepEqual(Object.values(ada.captions.lines).map((line) => line.source), ['template', 'model', 'model']);
    assert.ok(textOf(ada.recap).includes('$2,560 came your way, which the ledger found rather steady.'), 'the placeholder is filled with her exact figure');
    assert.ok(textOf(ada.recap).includes(AI_NOTE));
    // Bram's highlight used a placeholder that does not exist and was accepted on the second request.
    const bram = after.get(BRAM);
    assert.deepEqual(Object.values(bram.captions.lines).map((line) => line.source), ['model', 'retry', 'model']);
    assert.equal(bram.opened_at, '2026-12-31 10:00:00.000');
    // Shop's name is a word in every brief: nothing was sent, and the recap keeps the fixed lines.
    const shop = after.get(SHOP);
    assert.equal(shop.captions.skipped, 'privacy-gate');
    assert.deepEqual(shop.recap, before.get(SHOP).recap);
    assert.equal(shop.built_at, before.get(SHOP).built_at);
    assert.ok(!textOf(shop.recap).includes(AI_NOTE));

    // Two players, two requests each; nothing sent carries a digit about a player or any name from the figures.
    assert.equal(asked.length, 4);
    for (const serialised of asked) {
      const about = JSON.parse(serialised).input.filter((message) => message.role === 'user').map((message) => message.content).join('\n');
      assert.doesNotMatch(about, /\d/);
      assert.doesNotMatch(serialised, /Ada|Bram|Acme|Old Depot|0000000000004000/);
    }
    assert.equal((await captions([])).pending, 0, 'nobody is left in the queue');
  });

  test('a build after captions keeps the lines and still rewrites nothing', async () => {
    const result = await build('--apply');
    has(result.stats, { changed: 0, unchanged: 4, linesKept: 3, linesStale: 0 });
  });

  test('lines written for a story that has since changed are dropped', async () => {
    // Twenty job payouts give Bram a new figure to talk about, which changes his brief.
    const days = Array.from({ length: 20 }, (_, i) => `2026-09-${String(i + 1).padStart(2, '0')}`);
    await connection.query('INSERT INTO explorer_rollup_account_day (account_id, day, plugin_key, counterparty_type, inflow, txn_count) VALUES ?',
      [days.map((day) => [9002, day, 'excellentjobs', 'SYSTEM', '50.00', 1])]);
    const result = await build('--apply');
    has(result.stats, { linesKept: 2, linesStale: 1 });
    const rows = await stored();
    assert.equal(rows.get(BRAM).captions, null);
    assert.ok(!textOf(rows.get(BRAM).recap).includes(AI_NOTE));
    assert.notEqual(rows.get(ADA).captions, null, 'Ada\'s standing changed but her story did not, so her lines stay');
    assert.equal((await captions([])).pending, 1);
  });

  test('a mock run sends nothing and stores nothing', async () => {
    const { tally } = await captions(['--mock', '--limit', '1', '--sample', '1']);
    assert.deepEqual([tally.done, tally.written], [1, 0]);
    assert.equal((await stored()).get(BRAM).captions, null);
    assert.equal(said.at(-1), 'Mock run: nothing was sent and nothing was written.');
  });

  test('captions --apply refuses to start without a key', async () => {
    await assert.rejects(captions(['--apply'], { env: {} }), /OPENAI_API_KEY is not set/);
  });

  test('when every request fails the run stops early and stores nothing', async () => {
    // Six more players with Bram's figures, so there are enough requests to see the stop.
    const clones = Array.from({ length: 6 }, (_, i) => `eeeeeeeeeeee4eee8eee${String(i).padStart(12, '0')}`);
    for (const clone of clones) {
      await connection.query(
        'INSERT INTO treasury_wrapped (player_uuid_bin, edition, account_id, facts, recap) SELECT UNHEX(?), edition, account_id, facts, recap FROM treasury_wrapped WHERE player_uuid_bin = UNHEX(?)',
        [clone, BRAM]);
    }
    let asked = 0;
    const askFor = () => async () => {
      asked += 1;
      return { error: 'HTTP 401 (the key was refused)', usage: NO_USAGE };
    };
    await assert.rejects(captions(['--apply', '--concurrency', '1'], { askFor }), /Stopped: the first 5 requests all failed \(HTTP 401 \(the key was refused\)\)/);
    assert.equal(asked, 10, 'five players, each asked twice, and then no more');
    const [[{ written }]] = await connection.query('SELECT COUNT(*) AS written FROM treasury_wrapped WHERE captions IS NOT NULL AND player_uuid_bin NOT IN (UNHEX(?), UNHEX(?))', [ADA, SHOP]);
    assert.equal(Number(written), 0);
    await connection.query('DELETE FROM treasury_wrapped WHERE player_uuid_bin IN (?)', [clones.map((clone) => Buffer.from(clone, 'hex'))]);
  });

  test('lines are not stored over figures that changed while the model was writing', async () => {
    const askFor = (story, index) => async (serialised) => {
      await connection.query("UPDATE treasury_wrapped SET facts = JSON_SET(facts, '$.txns', 999999) WHERE player_uuid_bin = UNHEX(?)", [BRAM]);
      return mockAsk(story, index)(serialised);
    };
    const { tally } = await captions(['--apply'], { askFor });
    assert.deepEqual([tally.written, tally.moved], [0, 1]);
    assert.equal((await stored()).get(BRAM).captions, null);
    // The next build puts the true figures back.
    assert.equal((await build('--apply')).stats.changed, 1);
    assert.equal((await stored()).get(BRAM).facts.txns, 171);
  });

  test('the live path posts the checked brief with the key and stores what comes back', async () => {
    const KEY = 'sk-test-not-a-real-key';
    const lines = { tagline: 'The payroll clerk knows you by sight.', highlight: 'Your {paydays} paydays added up to {wages}.', signoff: 'The ledger tips its hat.' };
    const received = [];
    const server = createServer((request, response) => {
      let body = '';
      request.on('data', (chunk) => { body += chunk; });
      request.on('end', () => {
        received.push({ method: request.method, url: request.url, authorization: request.headers.authorization, body: JSON.parse(body) });
        response.writeHead(200, { 'content-type': 'application/json' });
        response.end(JSON.stringify({
          status: 'completed',
          output: [{ type: 'message', content: [{ type: 'output_text', text: JSON.stringify(lines) }] }],
          usage: { input_tokens: 1400, input_tokens_details: { cached_tokens: 1200 }, output_tokens: 60, output_tokens_details: { reasoning_tokens: 0 } },
        }));
      });
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    try {
      const env = { OPENAI_API_KEY: KEY, OPENAI_BASE_URL: `http://127.0.0.1:${server.address().port}/v1` };
      const { tally } = await captions(['--apply'], { env });
      assert.deepEqual([tally.written, tally.failed, tally.usage.input, tally.usage.cached], [1, 0, 1400, 1200]);
    } finally {
      await new Promise((resolve) => server.close(resolve));
    }
    assert.equal(received.length, 1);
    assert.deepEqual([received[0].method, received[0].url, received[0].authorization], ['POST', '/v1/responses', `Bearer ${KEY}`]);
    assert.deepEqual([received[0].body.model, received[0].body.store, received[0].body.reasoning], ['gpt-6-luna', false, { effort: 'low' }]);
    assert.doesNotMatch(JSON.stringify(received[0].body.input.slice(1)), /\d|Bram|Acme/);
    const bram = (await stored()).get(BRAM);
    assert.deepEqual(Object.values(bram.captions.lines).map((line) => line.source), ['model', 'model', 'model']);
    assert.ok(textOf(bram.recap).includes('Your 60 paydays added up to $4,800.'));
    assert.ok(said.some((line) => line === 'Tokens: 1,400 in (1,200 cached), 60 out. Cost: under $0.01.'));
    assert.ok(!said.join('\n').includes(KEY), 'the key never reaches the output');
  });

  test('nothing is written while the flag is on, unless the operator insists', async () => {
    await setFlag(true);
    try {
      await assert.rejects(build('--apply'), /flag is switched on/);
      await assert.rejects(captions(['--apply'], { askFor: mockAsk }), /flag is switched on/);
      assert.equal((await build()).applied, false, 'a dry run is still allowed');
      assert.equal((await build('--apply', '--allow-enabled')).applied, true);
    } finally {
      await setFlag(false);
    }
  });

  test('a season the rollups do not reach yet is refused', async () => {
    const options = parseArgs(['build', '--until', '2026-12-22', '--pause-ms', '0', '--apply'], TODAY);
    await assert.rejects(runBuild(connection, options, say), /only reaches 2026-12-21/);
  });

  test('a build that would remove a large part of an edition is refused', async () => {
    const strangers = Array.from({ length: 20 }, (_, i) => [Buffer.from(`ffffffffffff4fff8fff${String(i).padStart(12, '0')}`, 'hex'), 2026, 1, '{}', '{}']);
    await connection.query('INSERT INTO treasury_wrapped (player_uuid_bin, edition, account_id, facts, recap) VALUES ?', [strangers]);
    await assert.rejects(build('--apply'), /would remove 20 of the 24 stored recaps/);
    assert.equal((await stored()).size, 24);
    assert.equal((await build('--apply', '--allow-prune')).stats.removed, 20);
    assert.equal((await stored()).size, 4);
  });

  test('show finds a player by name or UUID', async () => {
    const lines = [];
    await runShow(connection, parseArgs(['show', 'bram'], TODAY), (line) => lines.push(line));
    assert.match(lines.join('\n'), /Your 2026 Wrapped/);
    assert.match(lines.join('\n'), /Opened 2026-12-31 10:00:00\.000 UTC/);
    const dashed = `${EDGE.slice(0, 8)}-${EDGE.slice(8, 12)}-${EDGE.slice(12, 16)}-${EDGE.slice(16, 20)}-${EDGE.slice(20)}`;
    const json = [];
    await runShow(connection, parseArgs(['show', dashed, '--json'], TODAY), (line) => json.push(line));
    assert.equal(JSON.parse(json[0]).facts.name, 'Edge');
    await assert.rejects(runShow(connection, parseArgs(['show', 'Nobody'], TODAY), () => {}), /No recap is stored for "Nobody"/);
  });

  test('status counts what is stored', async () => {
    const lines = [];
    const status = await runStatus(connection, parseArgs(['status', '--until', '2026-12-20'], TODAY), (line) => lines.push(line));
    assert.deepEqual(status.flag, { registered: true, enabled: false });
    has(status.editions[0], { edition: 2026, recaps: 4, withCaptions: 3, opened: 2 });
    assert.ok(lines.some((line) => line.includes('edition 2026 from 2026-03-01 to 2026-12-20')));
  });

  test('build --exclude leaves a flow out and reports it, and an entry that matches nothing stops the build', async () => {
    const dir = mkdtempSync(join(tmpdir(), 'wrapped-exclude-'));
    try {
      const listed = (entries) => {
        const path = join(dir, 'list.json');
        writeFileSync(path, JSON.stringify(entries));
        return path;
      };
      // Bram's payment to his firm: 12,000 out in one transaction.
      const flow = { account: 9002, day: '2026-10-12', plugin: 'treasury-core' };
      said.length = 0;
      const result = await build('--exclude', listed([{ ...flow, reason: 'made up' }]));
      assert.equal(result.applied, false);
      assert.ok(said.includes('Left out 1 flow for 1 player (--exclude): $0.00 in, $12,000.00 out, 1 transactions.'));
      assert.equal(said.some((line) => line.includes('made up')), false);

      await assert.rejects(build('--apply', '--exclude', listed([flow, { ...flow, day: '2026-10-13' }])), (error) => {
        assert.match(error.message, /entry 2: account 9002, day 2026-10-13, plugin "treasury-core"/);
        assert.doesNotMatch(error.message, /entry 1/);
        return true;
      });
      assert.equal((await stored()).get(BRAM)?.facts.excluded, undefined, 'nothing was written');
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
