// Reading userdata: what is imported, what is reported, and what stops the import.
//   node --test ops/economy-import/test/extract.test.mjs     (needs `npm ci` in economy-explorer)
import assert from 'node:assert/strict';
import { existsSync, readFileSync, readdirSync, statSync, utimesSync } from 'node:fs';
import { join } from 'node:path';
import { describe, test } from 'node:test';
import { parseUser } from '../lib/essentials.mjs';
import { parseAmount, show, toDecimal } from '../lib/money.mjs';
import { readSnapshot } from '../lib/snapshot.mjs';
import { parseArgs, runExtract } from '../import.mjs';
import { ADA, BEDROCK, BRAM, CLEO, DIRK, TOWN, folder, userFile } from './folder.mjs';

/** Runs extract over a folder and returns what it said, whether it wrote, and the snapshot. */
function extract(t, files, ...flags) {
  const place = folder(files);
  t.after(place.remove);
  const said = [];
  const ok = runExtract(parseArgs(['extract', '--userdata', place.userdata, '--out', place.out, ...flags]), (line) => said.push(line));
  assert.equal(existsSync(place.out), ok, 'a snapshot exists exactly when extract says it succeeded');
  const players = ok ? new Map(readSnapshot(readFileSync(place.out, 'utf8')).players.map((player) => [player.uuid, player])) : null;
  return { ok, said: said.join('\n'), players, place };
}

describe('amounts', () => {
  test('are exact, whatever their size or notation', () => {
    for (const [text, cents, exact] of [
      ['0', 0n, true], ['1234.5', 123450n, true], ['12345678901234567.89', 1234567890123456789n, true], ['1E+3', 100000n, true],
      ['1.5E-1', 15n, true], ['0.019', 1n, false], ['-0.019', -1n, false], ['-10000', -1000000n, true], ['.5', 50n, true], ['0E-10', 0n, true],
    ]) assert.deepEqual(parseAmount(text), { cents, exact }, text);
    for (const text of ['', '.', 'NaN', '1,000', '$5', '0x10', '1e99999']) assert.equal(parseAmount(text), null, text);
    assert.deepEqual([toDecimal(5n), toDecimal(-5n), toDecimal(0n), show(123456789n)], ['0.05', '-0.05', '0.00', '1,234,567.89']);
  });
});

describe('a userdata file', () => {
  test('gives the balance, name and last visit, and is not fooled by text inside other fields', () => {
    const user = parseUser(userFile({ name: 'Ada', money: '1234.56' }));
    assert.deepEqual(user, { name: 'Ada', cents: 123456n, exact: true, npc: false, baltopExempt: false, lastSeen: 1_790_000_060 });
  });

  test('keeps digits and names that YAML would read as numbers', () => {
    const user = parseUser('money: 12345678901234567.89\nlast-account-name: 007\n');
    assert.deepEqual([user.cents, user.name], [1234567890123456789n, '007']);
  });

  test('tolerates tags left by other plugins', () => {
    assert.equal(parseUser("money: '5'\nodd: !!set\n  a: null\nother: !custom x\n").cents, 500n);
  });

  test('is a problem, never a zero, when it cannot be read', () => {
    for (const text of ['', '\0\0\0\0', "money: '5", "money: 'lots'", 'money:\n  a: 1', "money: '1E+30'", 'just text']) {
      assert.ok(parseUser(text).problem, JSON.stringify(text));
    }
  });
});

describe('extract', () => {
  test('writes every player, and leaves the folder exactly as it was', (t) => {
    const files = { [ADA]: userFile({ name: 'Ada', money: '1234.56' }), [BRAM]: userFile({ name: 'Bram', money: '0' }), [BEDROCK]: userFile({ name: '.Cleo', money: '7' }) };
    const place = folder(files);
    t.after(place.remove);
    for (const file of readdirSync(place.userdata)) utimesSync(join(place.userdata, file), 1_700_000_000, 1_700_000_000);
    assert.ok(runExtract(parseArgs(['extract', '--userdata', place.userdata, '--out', place.out]), () => {}));
    const { players, total } = readSnapshot(readFileSync(place.out, 'utf8'));
    assert.deepEqual(players.map(({ uuid, name, cents }) => [uuid, name, cents]), [[BEDROCK, '.Cleo', 700n], [ADA, 'Ada', 123456n], [BRAM, 'Bram', 0n]]);
    assert.equal(total, 124156n);
    assert.deepEqual(readdirSync(place.userdata).sort(), Object.keys(files).map((uuid) => `${uuid}.yml`).sort());
    for (const [uuid, text] of Object.entries(files)) {
      const path = join(place.userdata, `${uuid}.yml`);
      assert.equal(readFileSync(path, 'utf8'), text);
      assert.equal(statSync(path).mtimeMs, 1_700_000_000_000);
    }
    assert.throws(() => runExtract(parseArgs(['extract', '--userdata', place.userdata, '--out', place.out]), () => {}), /never overwritten/);
  });

  test('refuses a folder whose balances were wiped', (t) => {
    const { ok, said } = extract(t, { [ADA]: userFile({ name: 'Ada', money: '0' }), [BRAM]: userFile({ name: 'Bram', money: '0' }) });
    assert.equal(ok, false);
    assert.match(said, /after its balances were overwritten/);
  });

  test('refuses when a file cannot be read, until the player is left out by name', (t) => {
    const files = { [ADA]: userFile({ name: 'Ada', money: '5' }), [BRAM]: '\0\0\0' };
    const refused = extract(t, files);
    assert.equal(refused.ok, false);
    assert.match(refused.said, new RegExp(`${BRAM}: not valid YAML`));
    assert.deepEqual([...extract(t, files, '--exclude', BRAM).players.keys()], [ADA]);
    assert.throws(() => extract(t, files, '--exclude', CLEO), /no file in this folder/);
  });

  test('asks what a missing balance is worth instead of assuming', (t) => {
    const files = { [ADA]: userFile({ name: 'Ada', money: '5' }), [BRAM]: userFile({ name: 'Bram' }) };
    assert.equal(extract(t, files).ok, false);
    assert.equal(extract(t, files, '--missing-balance', '250').players.get(BRAM).cents, 25000n);
  });

  test('reports NPC accounts and debts, and the total /baltop would have shown', (t) => {
    const { said, players } = extract(t, {
      [ADA]: userFile({ name: 'Ada', money: '1000.019' }),
      [BRAM]: userFile({ name: 'Bram', money: '-40' }),
      [CLEO]: userFile({ name: 'Cleo', money: '500', extra: 'baltop-exempt: true\n' }),
      [TOWN]: userFile({ name: 'town_Oak', money: '9000', extra: 'npc: true\n' }),
      'notes.txt': 'not a player',
    });
    assert.deepEqual([...players.values()].map(({ cents }) => cents), [100001n, 0n, 50000n]);
    for (const line of ['Total to import:     1,500.01', 'Total as /baltop:    960.01', `town_Oak (${TOWN}): 9,000.00`, '1 player owing 40.00', `Bram (${BRAM}): -40.00`, 'Fractions of a cent dropped: 1 player.', 'notes.txt']) {
      assert.ok(said.includes(line), line);
    }
  });

  test('gives a name two players claim to the one seen last, and keeps both balances', (t) => {
    const { players } = extract(t, {
      [ADA]: userFile({ name: 'Nova', money: '1', login: 1_700_000_000_000 }),
      [BRAM]: userFile({ name: 'nova', money: '2', login: 1_780_000_000_000 }),
      [DIRK]: userFile({ name: 'Ünusable', money: '3' }),
    });
    assert.deepEqual([...players.values()].map(({ name, cents }) => [name, cents]), [[null, 100n], ['nova', 200n], [null, 300n]]);
  });

  test('imports a government account under its own name, or the one given, even when it is marked as an NPC', (t) => {
    const files = {
      [ADA]: userFile({ name: 'CityHall', money: '50' }), [BRAM]: userFile({ name: 'Bram', money: '5' }),
      [CLEO]: userFile({ money: '7' }), [TOWN]: userFile({ name: 'old_town', money: '9000', extra: 'npc: true\n' }),
      // Seen later than CityHall, and would take the name from an ordinary player.
      [DIRK]: userFile({ name: 'cityhall', money: '3', login: 1_795_000_000_000 }),
    };
    const { players, said } = extract(t, files, '--government', ADA, '--government', `${CLEO}=government`, '--government', `${TOWN}=Oak Town`);
    assert.deepEqual([ADA, BRAM, CLEO, DIRK, TOWN].map((uuid) => { const { name, cents, government } = players.get(uuid); return [name, cents, government]; }),
      [['CityHall', 5000n, true], ['Bram', 500n, false], ['government', 700n, true], [null, 300n, false], ['Oak Town', 900000n, true]]);
    for (const line of ['Government accounts: 3', `Oak Town (${TOWN}): 9,000.00`, 'Total as /baltop:    65.00']) assert.ok(said.includes(line), line);
  });

  test('refuses a government account it cannot find, name or keep apart from another', (t) => {
    const files = { [ADA]: userFile({ name: 'CityHall', money: '50' }), [CLEO]: userFile({ money: '7' }) };
    for (const [flags, why] of [
      [[BRAM], /no file in this folder/], [[CLEO], /is missing/], [[`${CLEO}=`], /is missing/], [[`${CLEO}=eco`], /issues money/],
      [[ADA, `${CLEO}=cityHall`], /used for two accounts/], [['CityHall'], /takes a UUID/], [[ADA, ADA], /twice/],
    ]) assert.throws(() => extract(t, files, ...flags.flatMap((value) => ['--government', value])), why, String(flags));
    assert.throws(() => extract(t, files, '--government', ADA, '--exclude', ADA), /both left out/);
  });

  test('will not write the snapshot into the userdata folder', (t) => {
    const place = folder({ [ADA]: userFile({ name: 'Ada', money: '5' }) });
    t.after(place.remove);
    assert.throws(() => runExtract(parseArgs(['extract', '--userdata', place.userdata, '--out', join(place.userdata, 'x.json')]), () => {}), /outside/);
  });
});

describe('a snapshot', () => {
  const whole = (t) => { const { place } = extract(t, { [ADA]: userFile({ name: 'Ada', money: '5' }), [BRAM]: userFile({ name: 'Bram', money: '6' }) }); return readFileSync(place.out, 'utf8'); };
  test('is refused when it was cut short or edited', (t) => {
    const text = whole(t);
    assert.throws(() => readSnapshot(text.slice(0, -20)), /cut short/);
    assert.throws(() => readSnapshot(text.replace('"6.00"', '"600.00"')), /does not add up/);
    assert.throws(() => readSnapshot(text.replaceAll(BRAM, ADA)), /repeated/);
    assert.throws(() => readSnapshot(text.replace('"6.00"', '"-6.00"')), /not an amount/);
    assert.throws(() => readSnapshot(text.replace('"name":"Ada"', '"government":true,"name":null')), /government account's name is missing/);
    assert.throws(() => readSnapshot('{}'), /not a snapshot/);
  });
});

describe('the command line', () => {
  test('rejects options that do not belong to the command', () => {
    for (const [args, why] of [
      [[], /command is required/], [['load'], /needs --from/], [['extract', '--userdata', 'x'], /needs --out/], [['verify', '--from', 'x', '--apply'], /does not apply/],
      [['extract', '--userdata', 'x', '--out', 'y', '--missing-balance', '-1'], /must be an amount|ambiguous/], [['extract', '--userdata', 'x', '--out', 'y', '--exclude', 'Ada'], /UUID/],
    ]) assert.throws(() => parseArgs(args), why);
    assert.deepEqual(parseArgs(['load', '--from', 'x']), { command: 'load', from: 'x', apply: false, skipExisting: false });
  });
});
