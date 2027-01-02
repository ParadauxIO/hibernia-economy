// The snapshot is the file between reading the old economy and writing the new
// one. Once it exists, nothing that happens to the old plugin's files can change
// what is imported. Any source that can produce one can be loaded.
import { MAX_CENTS, parseAmount, toDecimal } from './money.mjs';
import { usableName } from './essentials.mjs';

const FORMAT = 'hibernia-economy-import';
const VERSION = 1;
const UUID = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;

/** Government accounts Treasury and the importer issue money from. Nobody's balance belongs in them. */
const ISSUERS = new Set(['treasuryingest', 'eco', 'starting-balances']);

/** Why a government account cannot have this name, or null. */
export function governmentNameProblem(name) {
  if (usableName(name) === null) return 'is missing or has characters Treasury cannot store';
  return ISSUERS.has(name.toLowerCase()) ? 'belongs to an account that issues money' : null;
}

const sum = (items) => items.reduce((total, { cents }) => total + cents, 0n);

/**
 * Turns userdata into the accounts to create.
 *
 * @param missing      cents for a player whose file holds no balance, or null if that has not been decided
 * @param governments  uuid → name (or null for the name on file) of accounts that belong to the government, not to a player
 * @returns { players, report }; players are { uuid, name, cents, lastSeen, government }
 */
export function planPlayers(users, { missing = null, governments = new Map() } = {}) {
  const npcs = users.filter((user) => user.npc && !governments.has(user.uuid));
  const people = users.filter((user) => !user.npc || governments.has(user.uuid))
    .map((user) => (governments.has(user.uuid) ? { ...user, government: true, name: governments.get(user.uuid) ?? user.name } : { ...user, government: false }));
  const noBalance = people.filter((user) => user.cents === null);
  const withMoney = people.map((user) => ({ ...user, cents: user.cents ?? missing ?? 0n }));
  const debtors = withMoney.filter((user) => user.cents < 0n);

  // A name belongs to one player. Essentials keeps the last name it saw for each
  // UUID, so after a rename two files can claim one; whoever was here last has it.
  // A government account's name is how plugins find it, so that one is never given up.
  const holders = new Map();
  for (const user of withMoney.filter(({ government }) => government)) {
    const problem = governmentNameProblem(user.name) ?? (holders.has(user.name.toLowerCase()) ? 'is used for two accounts' : null);
    if (problem) throw new Error(`The government account ${user.uuid} cannot be called ${JSON.stringify(user.name)}: the name ${problem}. Choose one with --government ${user.uuid}=<name>.`);
    holders.set(user.name.toLowerCase(), user);
  }
  for (const user of withMoney) {
    const name = usableName(user.name);
    if (!name) continue;
    const key = name.toLowerCase();
    const holder = holders.get(key);
    if (!holder || (!holder.government && (user.lastSeen ?? 0) > (holder.lastSeen ?? 0))) holders.set(key, user);
  }
  const players = withMoney.map((user) => {
    const name = usableName(user.name);
    return {
      uuid: user.uuid,
      name: name && holders.get(name.toLowerCase()) === user ? name : null,
      cents: user.cents > 0n ? user.cents : 0n,
      lastSeen: user.lastSeen,
      government: user.government,
    };
  });

  const counts = new Map();
  for (const { cents } of players) counts.set(cents, (counts.get(cents) ?? 0) + 1);
  return {
    players,
    report: {
      total: sum(players),
      funded: players.filter((player) => player.cents > 0n).length,
      // Essentials' own /baltop leaves out NPCs and exempt players, and counts debts.
      baltop: sum(withMoney.filter((user) => !user.baltopExempt && !user.npc)),
      commonest: [...counts].sort((a, b) => b[1] - a[1]).slice(0, 3),
      noBalance,
      debtors,
      debt: sum(debtors),
      rounded: withMoney.filter((user) => !user.exact).length,
      unnamed: players.filter((player) => player.name === null).length,
      governments: players.filter(({ government }) => government),
      npcs,
      npcMoney: sum(npcs.map((npc) => ({ cents: npc.cents ?? 0n }))),
    },
  };
}

export function writeSnapshot(players, { source, takenAt = new Date().toISOString() }) {
  const head = { format: FORMAT, version: VERSION, source, takenAt, count: players.length, total: toDecimal(sum(players)) };
  const rows = players.map(({ uuid, name, cents, lastSeen, government }) => JSON.stringify({ uuid, name, balance: toDecimal(cents), lastSeen, ...(government && { government }) }));
  return `${JSON.stringify(head, null, 2).slice(0, -2)},\n  "players": [\n    ${rows.join(',\n    ')}\n  ]\n}\n`;
}

/** Reads a snapshot back and checks it is whole: a truncated or hand-edited file must not be loaded. */
export function readSnapshot(text) {
  let data;
  try {
    data = JSON.parse(text);
  } catch {
    throw new Error('The snapshot is not valid JSON. It may have been cut short; extract it again.');
  }
  if (data?.format !== FORMAT || data.version !== VERSION || !Array.isArray(data.players)) throw new Error('This file is not a snapshot this version can load.');
  const uuids = new Set();
  const names = new Set();
  const players = data.players.map((row, index) => {
    const fail = (why) => { throw new Error(`Snapshot entry ${index + 1}: ${why}`); };
    if (!UUID.test(row?.uuid ?? '') || uuids.has(row.uuid)) fail('the UUID is missing, malformed or repeated.');
    uuids.add(row.uuid);
    const amount = typeof row.balance === 'string' ? parseAmount(row.balance) : null;
    if (!amount?.exact || amount.cents < 0n || amount.cents > MAX_CENTS) fail('the balance is not an amount the ledger can hold.');
    if (row.name !== null) {
      if (typeof row.name !== 'string' || usableName(row.name) === null || names.has(row.name.toLowerCase())) fail('the name is unusable or repeated.');
      names.add(row.name.toLowerCase());
    }
    if (row.lastSeen !== null && !Number.isSafeInteger(row.lastSeen)) fail('lastSeen is not a time.');
    if (row.government !== undefined && typeof row.government !== 'boolean') fail('government is neither true nor false.');
    if (row.government && governmentNameProblem(row.name)) fail(`a government account's name ${governmentNameProblem(row.name)}.`);
    return { uuid: row.uuid, name: row.name, cents: amount.cents, lastSeen: row.lastSeen, government: row.government ?? false };
  });
  const total = sum(players);
  if (data.count !== players.length || data.total !== toDecimal(total)) throw new Error('The snapshot does not add up to its own total. It was changed or cut short; extract it again.');
  if (total > MAX_CENTS) throw new Error('The total is larger than one ledger account can hold.');
  return { source: String(data.source), takenAt: String(data.takenAt), players, total };
}
