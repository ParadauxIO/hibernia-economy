// The importer against a real MariaDB carrying the repository's migrations.
//
//   IMPORT_TEST_DB=1 DB_HOST=127.0.0.1 DB_PORT=3306 DB_NAME=economy_upgrade DB_USERNAME=root DB_PASSWORD=... \
//     node --test ops/economy-import/test/integration.test.mjs
//
// The importer commits, so this cannot hide in a transaction. It refuses a
// database that already has players, and removes every row it added.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { after, afterEach, before, describe, test } from 'node:test';
import { runLoad, runVerify } from '../import.mjs';
import { ISSUER, connect, startingBalanceKey, uuidBytes } from '../lib/ledger.mjs';
import { ADA, BEDROCK, BRAM, CLEO, DIRK } from './folder.mjs';

const enabled = process.env.IMPORT_TEST_DB === '1';
const INVARIANTS = readFileSync(new URL('../../money-invariants.sql', import.meta.url), 'utf8');
const SEEN = 1_790_000_000;

const snapshotOf = (...players) => ({ source: 'EssentialsX', players, total: players.reduce((total, { cents }) => total + cents, 0n) });
const ada = { uuid: ADA, name: 'Ada', cents: 1234567890123456n, lastSeen: SEEN };
const bram = { uuid: BRAM, name: 'Bram', cents: 0n, lastSeen: SEEN };
const cleo = { uuid: CLEO, name: null, cents: 5n, lastSeen: null };
const all = snapshotOf(ada, bram, cleo);
const hall = { uuid: DIRK, name: 'CityHall', cents: 467204745n, lastSeen: SEEN, government: true };

describe('against a migrated database', { skip: !enabled && 'set IMPORT_TEST_DB=1 and DB_* to run' }, () => {
  let db;
  let marks;
  let said = [];
  const say = (line) => said.push(line);
  const run = (snapshot, options = {}) => { said = []; return runLoad(db, snapshot, { apply: true, skipExisting: false, ...options }, say); };
  const rows = async (sql, args) => (await db.query(sql, args))[0];
  const one = async (sql, args) => Object.values((await rows(sql, args))[0] ?? { none: null })[0];
  const balance = (uuid) => one("SELECT m.balance FROM accounts a JOIN account_balances_mat m USING (account_id) WHERE a.account_type = 'PERSONAL' AND a.owner_uuid_bin = ?", [uuidBytes(uuid)]);
  const counts = async () => Object.values((await rows('SELECT (SELECT COUNT(*) FROM accounts) a, (SELECT COUNT(*) FROM ledger_txns) t, (SELECT COUNT(*) FROM ledger_postings) p, (SELECT COUNT(*) FROM economy_players) e'))[0]).map(Number);
  /** What Treasury does when a player it does not know joins. */
  const treasurySeed = async (uuid, name, amount) => {
    const [{ insertId: id }] = await db.query("INSERT INTO accounts (account_type, owner_uuid_bin, display_name) VALUES ('PERSONAL', ?, ?)", [uuidBytes(uuid), uuid]);
    await db.query('INSERT INTO account_balances_mat (account_id) VALUES (?)', [id]);
    await db.query('INSERT INTO economy_players (player_uuid_bin, current_name, last_login_epoch) VALUES (?, ?, 1)', [uuidBytes(uuid), name]);
    const [{ insertId: txn }] = await db.query("INSERT INTO ledger_txns (message, initiator_uuid_bin, plugin_system, client_dedup_key) VALUES ('Initial player funds', ?, 'Treasury-Core', ?)", [uuidBytes(uuid), startingBalanceKey(uuid)]);
    const [{ insertId: gov }] = await db.query("INSERT INTO accounts (account_type, owner_uuid_bin, display_name, allow_overdraft, credit_limit) VALUES ('GOVERNMENT', ?, 'starting-balances', 1, -1)", [Buffer.alloc(16)]);
    await db.query('INSERT INTO account_balances_mat (account_id) VALUES (?)', [gov]);
    await db.query('INSERT INTO ledger_postings (txn_id, account_id, amount) VALUES ?', [[[txn, gov, `-${amount}`], [txn, id, amount]]]);
  };
  const healthy = async () => assert.equal((await rows(INVARIANTS))[0].status, 'OK');

  before(async () => {
    ({ connection: db } = await connect());
    assert.equal(Number(await one('SELECT COUNT(*) FROM economy_players')), 0, 'this test only runs against an empty, throwaway database');
    marks = {
      account: await one('SELECT COALESCE(MAX(account_id), 0) FROM accounts'),
      txn: await one('SELECT COALESCE(MAX(txn_id), 0) FROM ledger_txns'),
    };
  });
  const clean = async () => {
    await db.query('DELETE FROM ledger_postings WHERE txn_id > ?', [marks.txn]);
    await db.query('DELETE FROM ledger_txns WHERE txn_id > ?', [marks.txn]);
    await db.query('DELETE FROM accounts WHERE account_id > ?', [marks.account]);
    await db.query('DELETE FROM economy_players');
  };
  afterEach(clean);
  after(() => db.end());

  test('a dry run rehearses everything and leaves nothing', async () => {
    const before = await counts();
    assert.equal(await run(all, { apply: false }), true);
    assert.deepEqual(await counts(), before);
    assert.ok(said.some((line) => line.startsWith('Rehearsed: 3 players, 12,345,678,901,234.61 in total')));
  });

  test('an import writes balances, names and last visits, and the ledger still balances', async () => {
    assert.equal(await run(all), true);
    assert.deepEqual([await balance(ADA), await balance(BRAM), await balance(CLEO)], ['12345678901234.56', '0.00', '0.05']);
    assert.equal(await one("SELECT m.balance FROM accounts a JOIN account_balances_mat m USING (account_id) WHERE a.account_type = 'GOVERNMENT' AND a.display_name = ?", [ISSUER]), '-12345678901234.61');
    const people = await rows('SELECT current_name AS name, UNIX_TIMESTAMP(last_seen) AS seen, last_login_epoch AS login FROM economy_players ORDER BY player_uuid_bin');
    assert.deepEqual(people.map(({ name }) => name), ['Ada', 'Bram', CLEO.replaceAll('-', '').toUpperCase()]);
    assert.equal(Number(people[0].seen), SEEN);
    assert.deepEqual(people.map(({ login }) => login), [null, null, null], 'no login time, so the first login is not taxed for the time before');
    await healthy();
    assert.equal(await runVerify(db, all, say), true);
  });

  test('takes the starting-balance key for everyone, so Treasury never pays a starting balance on top', async () => {
    await run(all);
    for (const { uuid } of all.players) {
      await assert.rejects(db.query("INSERT INTO ledger_txns (message, initiator_uuid_bin, client_dedup_key) VALUES ('Initial player funds', ?, ?)", [uuidBytes(uuid), startingBalanceKey(uuid)]), { code: 'ER_DUP_ENTRY' });
    }
  });

  test('running it again changes nothing, and a later snapshot adds only who is new', async () => {
    await run(snapshotOf(ada, bram));
    const before = await counts();
    assert.equal(await run(snapshotOf(ada, bram)), true);
    assert.deepEqual(await counts(), before);
    assert.equal(await run(all), true);
    assert.deepEqual([await balance(ADA), await balance(CLEO)], ['12345678901234.56', '0.05']);
    await healthy();
  });

  test('refuses when Treasury got there first, and can work around those players', async () => {
    await treasurySeed(BRAM, 'Bram', '10000.00');
    const before = await counts();
    assert.equal(await run(all), false);
    assert.deepEqual(await counts(), before, 'nobody is imported when somebody is in the way');
    assert.ok(said.some((line) => line.includes(`Bram (${BRAM}): 10000.00 in Treasury, 0.00 in the snapshot`)));

    assert.equal(await run(all, { skipExisting: true }), true);
    assert.deepEqual([await balance(ADA), await balance(BRAM)], ['12345678901234.56', '10000.00']);
    assert.equal(Number(await one('SELECT last_login_epoch FROM economy_players WHERE player_uuid_bin = ?', [uuidBytes(BRAM)])), 1);
    await healthy();
    assert.equal(await runVerify(db, all, say), false);
  });

  test('a failure part-way saves nothing', async () => {
    // The key is already spent, so the last player's entry breaks a unique index after the others were written.
    await db.query("INSERT INTO ledger_txns (message, initiator_uuid_bin, client_dedup_key) VALUES ('in the way', ?, ?)", [uuidBytes(CLEO), startingBalanceKey(CLEO)]);
    const before = await counts();
    await assert.rejects(run(all), { code: 'ER_DUP_ENTRY' });
    assert.deepEqual(await counts(), before);
  });

  test('a name the database already gives to someone else is left with them', async () => {
    await db.query("INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (?, 'ADA')", [uuidBytes(BEDROCK)]);
    assert.equal(await run(all), true);
    assert.equal(await balance(ADA), '12345678901234.56');
    assert.equal(await one('SELECT current_name FROM economy_players WHERE player_uuid_bin = ?', [uuidBytes(ADA)]), ADA.replaceAll('-', '').toUpperCase());
  });

  test('warns about a player named like a government account', async () => {
    await db.query("INSERT INTO accounts (account_type, owner_uuid_bin, display_name) VALUES ('GOVERNMENT', ?, 'ada')", [Buffer.alloc(16)]);
    assert.equal(await run(all), true);
    assert.ok(said.includes('  ada'));
  });

  const government = async (name) => (await rows("SELECT a.account_id AS id, m.balance, a.allow_overdraft AS overdraft FROM accounts a JOIN account_balances_mat m USING (account_id) WHERE a.account_type = 'GOVERNMENT' AND a.display_name = ?", [name]))[0];

  test('a government account gets the money, and payments to the old account by UUID or by name reach it', async () => {
    const snapshot = snapshotOf(ada, hall);
    assert.equal(await run(snapshot, { apply: false }), true);
    assert.equal(await government('CityHall'), undefined, 'a dry run leaves no account behind');
    assert.equal(await run(snapshot), true);
    const account = await government('CityHall');
    assert.deepEqual([account.balance, Number(account.overdraft)], ['4672047.45', 0]);
    assert.equal(await balance(DIRK), null, 'no wallet beside it');
    // Vault by name goes name → UUID → redirect, as VaultEconomyAdapter does.
    assert.equal(await one('SELECT r.account_id FROM economy_players p JOIN account_redirects r ON r.redirect_uuid_bin = p.player_uuid_bin WHERE p.name_lower = ?', ['cityhall']), account.id);
    assert.equal(said.some((line) => line.includes('refuse to pay')), false);
    await healthy();
    assert.equal(await runVerify(db, snapshot, say), true);

    const before = await counts();
    assert.equal(await run(snapshot), true);
    assert.deepEqual(await counts(), before, 'running it again changes nothing');
    await db.query('UPDATE account_balances_mat SET balance = 1 WHERE account_id = ?', [account.id]);
    assert.equal(await runVerify(db, snapshot, say), false);
  });

  test('uses a government account Treasury made on its first start, but not one that has been used', async () => {
    const [{ insertId: made }] = await db.query("INSERT INTO accounts (account_type, owner_uuid_bin, display_name, allow_overdraft, credit_limit) VALUES ('GOVERNMENT', ?, 'CityHall', 1, -1)", [Buffer.alloc(16)]);
    await db.query('INSERT INTO account_balances_mat (account_id) VALUES (?)', [made]);
    assert.equal(await run(snapshotOf(hall)), true);
    const used = await government('CityHall');
    assert.deepEqual([Number(used.id), used.balance], [Number(made), '4672047.45']);
    await healthy();

    // The same account, now with a history, and nothing to say this import wrote it.
    await db.query('DELETE FROM account_redirects');
    const before = await counts();
    assert.equal(await run(snapshotOf(hall)), false);
    assert.deepEqual(await counts(), before);
  });

  test('refuses a government account whose owner already has a wallet, or whose name is another player\'s', async () => {
    await treasurySeed(DIRK, 'CityHall', '10000.00');
    assert.equal(await run(snapshotOf(hall)), false);
    await clean();
    await db.query("INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (?, 'cityhall')", [uuidBytes(BEDROCK)]);
    const before = await counts();
    await assert.rejects(run(snapshotOf(hall)), /Another player already holds the name CityHall/);
    assert.deepEqual(await counts(), before);
  });

  test('verify notices a balance that changed', async () => {
    await run(all);
    await db.query("UPDATE account_balances_mat m JOIN accounts a USING (account_id) SET m.balance = 0 WHERE a.owner_uuid_bin = ? AND a.account_type = 'PERSONAL'", [uuidBytes(ADA)]);
    said = [];
    assert.equal(await runVerify(db, all, say), false);
    assert.ok(said.some((line) => line.includes('expected 12345678901234.56, found 0.00')));
  });
});
