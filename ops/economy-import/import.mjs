#!/usr/bin/env node
// One-time import of player balances from another economy plugin into Treasury.
// wiki/importing-balances.md is the runbook. Read it first: the order of the
// steps is what keeps the old balances safe.
import { existsSync, readFileSync, realpathSync, statSync, writeFileSync } from 'node:fs';
import { basename, dirname, join, resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';
import { parseArgs as parseCli } from 'node:util';
import { readUserdata } from './lib/essentials.mjs';
import { connect, load, verify } from './lib/ledger.mjs';
import { parseAmount, show } from './lib/money.mjs';
import { planPlayers, readSnapshot, writeSnapshot } from './lib/snapshot.mjs';

export const USAGE = `Usage: node ops/economy-import/import.mjs <command> [options]

Commands
  extract    read an EssentialsX userdata folder into a snapshot file. Touches no database, changes nothing in the folder.
  load       write a snapshot to the economy database. Without --apply it rehearses the whole import and undoes it.
  verify     check that every account in a snapshot holds the amount that was imported. Reads only.

extract
  --userdata <folder>          a COPY of plugins/Essentials/userdata, taken with the server stopped
  --out <file>                 the snapshot to write. Never overwrites.
  --missing-balance <amount>   what to give players whose file holds no balance: Essentials' own starting-balance setting
  --exclude <uuid>             leave this player out. Repeatable.
  --government <uuid>[=<name>] import this one as a government account, called what its file says or the name given. Repeatable.

load
  --from <file>                the snapshot
  --skip-existing              leave players who already have a Treasury account as they are, instead of refusing
  --apply                      save the import

verify
  --from <file>                the snapshot

Environment for load and verify: DB_HOST, DB_PORT, DB_NAME, DB_USERNAME, DB_PASSWORD.`;

const OPTIONS = {
  userdata: { type: 'string' }, out: { type: 'string' }, 'missing-balance': { type: 'string' }, exclude: { type: 'string', multiple: true }, government: { type: 'string', multiple: true },
  from: { type: 'string' }, 'skip-existing': { type: 'boolean' }, apply: { type: 'boolean' }, help: { type: 'boolean', short: 'h' },
};
const COMMANDS = {
  extract: { needs: ['userdata', 'out'], takes: ['userdata', 'out', 'missing-balance', 'exclude', 'government'] },
  load: { needs: ['from'], takes: ['from', 'skip-existing', 'apply'] },
  verify: { needs: ['from'], takes: ['from'] },
};

function usage(message) {
  const error = new Error(message);
  error.usage = true;
  return error;
}

export function parseArgs(argv) {
  let parsed;
  try {
    parsed = parseCli({ args: argv, options: OPTIONS, allowPositionals: true, strict: true });
  } catch (error) {
    throw usage(error.message);
  }
  const { values, positionals: [command, ...rest] } = parsed;
  if (values.help) return { command: 'help' };
  if (!command || !Object.hasOwn(COMMANDS, command)) throw usage('A command is required: extract, load or verify.');
  if (rest.length) throw usage(`${command} takes no arguments.`);
  const { needs, takes } = COMMANDS[command];
  const stray = Object.keys(values).find((name) => !takes.includes(name));
  if (stray) throw usage(`--${stray} does not apply to ${command}.`);
  const absent = needs.find((name) => !values[name]);
  if (absent) throw usage(`${command} needs --${absent}.`);
  if (command !== 'extract') return { command, from: values.from, apply: Boolean(values.apply), skipExisting: Boolean(values['skip-existing']) };

  const missing = values['missing-balance'] === undefined ? null : parseAmount(values['missing-balance']);
  if (values['missing-balance'] !== undefined && (!missing?.exact || missing.cents < 0n)) throw usage('--missing-balance must be an amount such as 100 or 99.50.');
  const excluded = new Set((values.exclude ?? []).map((uuid) => uuid.toLowerCase()));
  const governments = new Map();
  for (const value of values.government ?? []) {
    const [, uuid, name = null] = /^([^=]*)(?:=(.*))?$/s.exec(value);
    if (governments.has(uuid.toLowerCase())) throw usage(`--government names ${uuid} twice.`);
    governments.set(uuid.toLowerCase(), name);
  }
  for (const [option, uuids] of [['exclude', excluded], ['government', governments.keys()]]) {
    for (const uuid of uuids) if (!/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(uuid)) throw usage(`--${option} takes a UUID with dashes, not ${JSON.stringify(uuid)}.`);
  }
  for (const uuid of governments.keys()) if (excluded.has(uuid)) throw usage(`${uuid} is both left out and a government account.`);
  return { command, userdata: values.userdata, out: values.out, missing: missing?.cents ?? null, excluded, governments };
}

const count = (number, noun) => `${number.toLocaleString('en-US')} ${noun}${number === 1 ? '' : 's'}`;
const label = ({ name, uuid }) => (name ? `${name} (${uuid})` : uuid);

function sayList(say, items, line, limit = 20) {
  for (const item of items.slice(0, limit)) say(`  ${line(item)}`);
  if (items.length > limit) say(`  … and ${count(items.length - limit, 'more')}`.replace(/mores$/, 'more'));
}

/** @returns true when the snapshot was written */
export function runExtract({ userdata, out, missing, excluded, governments }, say = console.log) {
  if (!existsSync(userdata) || !statSync(userdata).isDirectory()) throw new Error(`There is no folder at ${userdata}.`);
  if (existsSync(out)) throw new Error(`${out} already exists. Snapshots are never overwritten; choose another name.`);
  if (!existsSync(dirname(resolve(out)))) throw new Error(`There is no folder at ${dirname(out)}.`);
  const target = join(realpathSync(dirname(resolve(out))), basename(out));
  if (target.startsWith(realpathSync(userdata) + sep)) throw new Error('Write the snapshot somewhere outside the userdata folder.');

  const { users, problems, ignored } = readUserdata(userdata, { excluded });
  const found = new Set([...users, ...problems].map(({ uuid }) => uuid));
  const absent = [...governments.keys()].filter((uuid) => !found.has(uuid));
  if (absent.length) throw new Error(`--government names an account with no file in this folder: ${absent.join(', ')}`);
  const { players, report } = planPlayers(users, { missing, governments });
  say(`Read ${count(users.length + problems.length, 'userdata file')}.`);
  if (excluded.size) say(`Left out with --exclude: ${count(excluded.size, 'player')}.`);
  if (ignored.length) {
    say(`Ignored, because the name is not <uuid>.yml: ${count(ignored.length, 'file')}.`);
    sayList(say, ignored, (file) => file, 5);
  }
  say('');
  say(`Players to import:   ${players.length.toLocaleString('en-US')}, of whom ${report.funded.toLocaleString('en-US')} have money`);
  say(`Total to import:     ${show(report.total)}`);
  say(`Total as /baltop:    ${show(report.baltop)}  (compare with the server total /baltop showed before the server stopped)`);
  say(`Commonest balances:  ${report.commonest.map(([cents, holders]) => `${show(cents)} × ${holders.toLocaleString('en-US')}`).join(', ') || 'none'}`);
  say('');
  if (report.governments.length) {
    say(`Government accounts: ${report.governments.length.toLocaleString('en-US')}, counted in the totals above.`);
    sayList(say, report.governments, (account) => `${label(account)}: ${show(account.cents)}`, 100);
  }
  if (report.npcs.length) {
    say(`Not imported: ${count(report.npcs.length, 'NPC or plugin account')} holding ${show(report.npcMoney)}.`);
    sayList(say, report.npcs.filter(({ cents }) => cents).sort((a, b) => (a.cents < b.cents ? 1 : -1)), (npc) => `${label(npc)}: ${show(npc.cents)}`);
  }
  if (report.debtors.length) {
    say(`In debt, imported as 0.00 because a Treasury wallet cannot go below zero: ${count(report.debtors.length, 'player')} owing ${show(-report.debt)}.`);
    sayList(say, report.debtors, (user) => `${label(user)}: ${show(user.cents)}`);
  }
  if (report.rounded) say(`Fractions of a cent dropped: ${count(report.rounded, 'player')}.`);
  if (report.unnamed) say(`No usable name, or a name a more recent player now has: ${count(report.unnamed, 'player')}. Their money is imported; the name fills in when they next join.`);

  const blockers = [];
  if (problems.length) {
    say(`Unreadable: ${count(problems.length, 'file')}. Restore each from a backup, or leave the player out with --exclude.`);
    sayList(say, problems, ({ uuid, problem }) => `${uuid}: ${problem}`, 100);
    blockers.push('some files could not be read');
  }
  if (report.noBalance.length && missing === null) {
    say(`No balance in the file: ${count(report.noBalance.length, 'player')}. Essentials gives such a player its starting-balance setting; pass that amount as --missing-balance.`);
    sayList(say, report.noBalance, label);
    blockers.push('some players have no balance on file');
  }
  if (report.total === 0n) blockers.push('no player has any money, which is what a userdata folder looks like after its balances were overwritten');
  if (blockers.length) {
    say(`\nNo snapshot was written: ${blockers.join('; ')}.`);
    return false;
  }
  writeFileSync(target, writeSnapshot(players, { source: 'EssentialsX' }), { flag: 'wx', mode: 0o600 });
  say(`\nSnapshot written to ${target}. Keep it: load and verify both read it.`);
  return true;
}

/** @returns true when the import was saved, or would have been, or already had been */
export async function runLoad(connection, snapshot, { apply, skipExisting }, say = console.log) {
  const result = await load(connection, snapshot, { apply, skipExisting });
  if (result.imported.length) say(`Already imported, left alone: ${count(result.imported.length, 'player')}.`);
  if (result.existing.length) {
    say(`Already have a Treasury account that this import did not create: ${count(result.existing.length, 'player')}.`);
    sayList(say, result.existing, (player) => `${label(player)}: ${player.balance} in Treasury, ${show(player.cents)} in the snapshot`);
  }
  if (result.refused) {
    say('\nNothing was written. Treasury has been running with players on it, or Essentials asked it for balances.');
    say('If the database holds nothing worth keeping, empty it and start again. To import everyone else and settle these by hand, pass --skip-existing.');
    return false;
  }
  if (!result.fresh.length) {
    say('Nothing left to import.');
    return true;
  }
  say(`${result.applied ? 'Imported' : 'Rehearsed'}: ${count(result.fresh.length, 'player')}, ${show(result.total)} in total. Every balance was read back and matches the snapshot.`);
  if (result.clashes.length) {
    say('These players share a name with a government account, so Treasury will refuse to pay them by plugin until one is renamed or a redirect is set:');
    sayList(say, result.clashes, (name) => name);
  }
  const governments = result.fresh.filter(({ government }) => government);
  if (governments.length) {
    say(`Government accounts, with payments to the old account sent on to each: ${governments.length.toLocaleString('en-US')}.`);
    sayList(say, governments, (account) => `${label(account)}: ${show(account.cents)}`, 100);
  }
  if (!result.applied) say('Dry run: everything was undone. Run again with --apply to save it.');
  return true;
}

/** @returns true when every balance matches */
export async function runVerify(connection, snapshot, say = console.log) {
  const wrong = await verify(connection, snapshot);
  if (!wrong.length) {
    say(`All ${count(snapshot.players.length, 'account')} match the snapshot: ${show(snapshot.total)} in total.`);
    return true;
  }
  say(`${count(wrong.length, 'account')} of ${snapshot.players.length.toLocaleString('en-US')} do not match the snapshot:`);
  sayList(say, wrong, (row) => `${label(row)}: expected ${row.expected}, ${row.actual === null ? 'no account' : `found ${row.actual}${row.imported ? '' : ' (not imported)'}`}`);
  return false;
}

async function main() {
  const options = parseArgs(process.argv.slice(2));
  if (options.command === 'help') return console.log(USAGE);
  if (options.command === 'extract') {
    if (!runExtract(options)) process.exitCode = 1;
    return undefined;
  }
  const snapshot = readSnapshot(readFileSync(options.from, 'utf8'));
  console.log(`Snapshot: ${snapshot.source}, taken ${snapshot.takenAt}, ${count(snapshot.players.length, 'player')}, ${show(snapshot.total)} in total`);
  try {
    const { connection, target } = await connect();
    console.log(`Database: ${target}\n`);
    try {
      const ok = options.command === 'load' ? await runLoad(connection, snapshot, options) : await runVerify(connection, snapshot);
      if (!ok) process.exitCode = 1;
    } finally {
      await connection.end().catch(() => {});
    }
  } catch (error) {
    // A driver message can quote connection details or data, so only its code is shown.
    if (error.sqlState || error.syscall) throw new Error(`Database error (${error.code}). Nothing was saved unless the lines above say it was.`);
    throw error;
  }
  return undefined;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch((error) => {
    console.error(error.usage ? `${error.message}\nRun with --help for the options.` : error.message);
    process.exitCode = 1;
  });
}
