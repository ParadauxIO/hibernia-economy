// Writes a snapshot into the economy database.
//
// Everything happens in one transaction that is checked before it is committed,
// so an import is either complete and correct or it did not happen.
import { createHash } from 'node:crypto';
import { fromExplorer } from './explorer-packages.mjs';
import { toDecimal } from './money.mjs';

/** The account the imported money is issued from, and the plugin name on each entry. Treasury protects it (TreasuryConstants). */
export const ISSUER = 'TreasuryIngest';
const NOBODY = Buffer.alloc(16);
/** TreasuryConstants.VIRTUAL_TREASURY_INITIATOR */
const TREASURY = Buffer.from('00000000000000000000000000000001', 'hex');
const TABLES = ['accounts', 'account_balances_mat', 'account_redirects', 'economy_players', 'ledger_txns', 'ledger_postings'];
const BATCH = 500;

export const uuidBytes = (uuid) => Buffer.from(uuid.replaceAll('-', ''), 'hex');
const hex = (bytes) => bytes.toString('hex');

/**
 * The key Treasury puts on a player's starting balance (LedgerServiceImpl
 * .resolveOrCreatePersonal). Treasury offers the starting balance to any account
 * it finds at zero and relies on this key, which is unique, to pay it only once.
 * An imported balance is the player's starting balance, so it takes the key.
 * Under any other key a player would be handed the starting balance on top, the
 * first time their account was at zero.
 */
export const startingBalanceKey = (uuid) => createHash('sha256').update(`starting-balance:${uuid}`).digest();

export async function connect(env = process.env) {
  if (!env.DB_HOST || !env.DB_NAME || !env.DB_USERNAME) throw new Error('DB_HOST, DB_NAME and DB_USERNAME are required.');
  const connection = await fromExplorer('mysql2/promise').createConnection({
    host: env.DB_HOST, port: Number(env.DB_PORT ?? 3306), database: env.DB_NAME, user: env.DB_USERNAME, password: env.DB_PASSWORD,
    connectTimeout: 10_000, charset: 'utf8mb4', supportBigNumbers: true, bigNumberStrings: true,
  });
  await connection.query("SET SESSION sql_mode = CONCAT(@@sql_mode, ',STRICT_ALL_TABLES'), time_zone = '+00:00', innodb_lock_wait_timeout = 10");
  return { connection, target: `${env.DB_HOST}:${env.DB_PORT ?? 3306}/${env.DB_NAME}` };
}

async function requireSchema(connection) {
  const [rows] = await connection.query('SELECT table_name AS name FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name IN (?)', [TABLES]);
  if (rows.length !== TABLES.length) throw new Error('This database does not have the economy schema yet. Treasury creates it on its first start.');
}

/** Runs a query for every batch and collects the rows. `args` turns a batch into the query's parameters. */
async function inBatches(connection, items, sql, args) {
  const rows = [];
  for (let i = 0; i < items.length; i += BATCH) {
    const [result] = await connection.query(sql, args(items.slice(i, i + BATCH)));
    if (Array.isArray(result)) rows.push(...result);
  }
  return rows;
}

/**
 * What the database holds for these players: uuid hex → { accountId, balance, imported }.
 *
 * A government entry's account is the one its UUID redirects to. Anything else in
 * its way (a wallet, another redirect, an account of that name already in use)
 * is returned as an account that was not imported.
 */
async function accountsOf(connection, entries) {
  const accounts = new Map();
  const players = entries.filter(({ government }) => !government);
  for (const entry of entries.filter(({ government }) => government)) {
    const [[row]] = await connection.query(
      `SELECT a.account_id AS id, COALESCE(m.balance, 0.00) AS balance,
              (a.account_type = 'GOVERNMENT' AND a.is_archived = 0 AND a.display_name = ? AND r.account_id IS NOT NULL) AS linked
         FROM accounts a
         LEFT JOIN account_balances_mat m ON m.account_id = a.account_id
         LEFT JOIN account_redirects r ON r.account_id = a.account_id AND r.redirect_uuid_bin = ?
        WHERE (a.account_type = 'PERSONAL' AND a.owner_uuid_bin = ?)
           OR a.account_id = (SELECT account_id FROM account_redirects WHERE redirect_uuid_bin = ?)
           OR (a.account_type = 'GOVERNMENT' AND a.display_name = ?
               AND (a.is_archived = 1 OR EXISTS (SELECT 1 FROM ledger_postings p WHERE p.account_id = a.account_id)))
        ORDER BY linked DESC LIMIT 1`,
      [entry.name, uuidBytes(entry.uuid), uuidBytes(entry.uuid), uuidBytes(entry.uuid), entry.name]);
    if (row) accounts.set(hex(uuidBytes(entry.uuid)), { accountId: row.id, balance: String(row.balance), imported: false, linked: Number(row.linked) === 1 });
  }
  for (const row of await inBatches(connection, players,
    `SELECT a.owner_uuid_bin AS owner, a.account_id AS id, COALESCE(m.balance, 0.00) AS balance
       FROM accounts a LEFT JOIN account_balances_mat m ON m.account_id = a.account_id
      WHERE a.account_type = 'PERSONAL' AND a.owner_uuid_bin IN (?)`,
    (batch) => [batch.map(({ uuid }) => uuidBytes(uuid))])) {
    accounts.set(hex(row.owner), { accountId: row.id, balance: String(row.balance), imported: false });
  }
  const owners = new Map(entries.map(({ uuid }) => [hex(startingBalanceKey(uuid)), hex(uuidBytes(uuid))]));
  for (const row of await inBatches(connection, entries,
    'SELECT client_dedup_key AS dedup FROM ledger_txns WHERE plugin_system = ? AND client_dedup_key IN (?)',
    (batch) => [ISSUER, batch.map(({ uuid }) => startingBalanceKey(uuid))])) {
    const account = accounts.get(owners.get(hex(row.dedup)));
    if (account) account.imported = account.linked !== false;
  }
  return accounts;
}

/** Splits a snapshot by what the database already holds. */
async function sortPlayers(connection, players) {
  const accounts = await accountsOf(connection, players);
  const sorted = { fresh: [], imported: [], existing: [] };
  for (const player of players) {
    const account = accounts.get(hex(uuidBytes(player.uuid)));
    if (!account) sorted.fresh.push(player);
    else sorted[account.imported ? 'imported' : 'existing'].push({ ...player, balance: account.balance });
  }
  return sorted;
}

async function issuerAccount(connection) {
  const [[existing]] = await connection.query(
    `SELECT a.account_id AS id, a.is_archived AS archived, a.allow_overdraft AS overdraft, a.credit_limit < 0 AS unlimited, COALESCE(m.balance, 0.00) AS balance
       FROM accounts a LEFT JOIN account_balances_mat m ON m.account_id = a.account_id
      WHERE a.account_type = 'GOVERNMENT' AND a.display_name = ? LIMIT 1`, [ISSUER]);
  if (existing) {
    if (Number(existing.archived) || !Number(existing.overdraft) || !Number(existing.unlimited)) {
      throw new Error(`The ${ISSUER} government account exists but is archived or has a credit limit, so it cannot issue money.`);
    }
    return { id: existing.id, balance: String(existing.balance) };
  }
  const [{ insertId }] = await connection.query(
    `INSERT INTO accounts (account_type, owner_uuid_bin, display_name, requires_authorization, is_archived, allow_overdraft, credit_limit)
     VALUES ('GOVERNMENT', ?, ?, 0, 0, 1, -1)`, [NOBODY, ISSUER]);
  await connection.query('INSERT INTO account_balances_mat (account_id, balance, version) VALUES (?, 0.00, 0)', [insertId]);
  return { id: insertId, balance: '0.00' };
}

async function writeNames(connection, players, now) {
  const known = new Set((await inBatches(connection, players, 'SELECT player_uuid_bin AS uuid FROM economy_players WHERE player_uuid_bin IN (?)',
    (batch) => [batch.map(({ uuid }) => uuidBytes(uuid))])).map((row) => hex(row.uuid)));
  const named = players.filter(({ name }) => name);
  const taken = new Set((await inBatches(connection, named, 'SELECT LOWER(current_name) AS name FROM economy_players WHERE name_lower IN (?)',
    (batch) => [batch.map(({ name }) => name.toLowerCase())])).map((row) => row.name));
  // A player Treasury has already seen keeps the row it wrote. last_login_epoch stays
  // empty for the rest: balance tax is charged from it, and nobody should be taxed at
  // their first login for time spent away before this economy existed.
  const unknown = players.filter(({ uuid }) => !known.has(hex(uuidBytes(uuid))));
  await inBatches(connection, unknown,
    `INSERT INTO economy_players (player_uuid_bin, current_name, first_seen, last_seen) VALUES ?`,
    (batch) => [batch.map(({ uuid, name, lastSeen }) => {
      const at = new Date((lastSeen ?? now) * 1000).toISOString().slice(0, 19).replace('T', ' ');
      // HEX(uuid) is how economy_players records "no name known"; the next login fills it in.
      return [uuidBytes(uuid), name && !taken.has(name.toLowerCase()) ? name : hex(uuidBytes(uuid)).toUpperCase(), at, at];
    })]);
}

/**
 * Creates the government accounts and sends payments for each old UUID to them.
 * The UUID also keeps its name in economy_players: a plugin that pays by name
 * reaches the redirect through that row (VaultEconomyAdapter.resolveUuid).
 *
 * @returns uuid → account id
 */
async function writeGovernments(connection, entries, source) {
  const ids = new Map();
  for (const { uuid, name } of entries) {
    // Treasury creates the accounts its config names on its first start. One that was never used is adopted.
    const [[existing]] = await connection.query("SELECT account_id AS id FROM accounts WHERE account_type = 'GOVERNMENT' AND display_name = ? LIMIT 1", [name]);
    let id = existing?.id;
    if (!id) {
      [{ insertId: id }] = await connection.query(
        `INSERT INTO accounts (account_type, owner_uuid_bin, display_name, requires_authorization, is_archived, allow_overdraft, credit_limit)
         VALUES ('GOVERNMENT', ?, ?, 0, 0, 0, 0.00)`, [NOBODY, name]);
    }
    await connection.query('INSERT INTO account_balances_mat (account_id, balance, version) VALUES (?, 0.00, 0) ON DUPLICATE KEY UPDATE account_id = account_id', [id]);
    const [[named]] = await connection.query('SELECT 1 FROM economy_players WHERE player_uuid_bin = ? AND current_name = ?', [uuidBytes(uuid), name]);
    if (!named) throw new Error(`Another player already holds the name ${name} in the database, so payments to that government account by name would go to them. Nothing was saved.`);
    await connection.query('INSERT INTO account_redirects (redirect_uuid_bin, account_id, note) VALUES (?, ?, ?)', [uuidBytes(uuid), id, `${source} import`]);
    ids.set(hex(uuidBytes(uuid)), id);
  }
  return ids;
}

async function writeBalances(connection, entries, issuer, source) {
  const players = entries.filter(({ government }) => !government);
  const bytes = (batch) => batch.map(({ uuid }) => uuidBytes(uuid));
  await inBatches(connection, players,
    `INSERT INTO accounts (account_type, owner_uuid_bin, display_name, requires_authorization, is_archived, allow_overdraft, credit_limit) VALUES ?`,
    (batch) => [batch.map(({ uuid }) => ['PERSONAL', uuidBytes(uuid), uuid, 0, 0, 0, '0.00'])]);
  const ids = new Map((await inBatches(connection, players,
    "SELECT account_id AS id, owner_uuid_bin AS owner FROM accounts WHERE account_type = 'PERSONAL' AND owner_uuid_bin IN (?)", (batch) => [bytes(batch)]))
    .map((row) => [hex(row.owner), row.id]));
  for (const [uuid, id] of await writeGovernments(connection, entries.filter(({ government }) => government), source)) ids.set(uuid, id);
  const idOf = ({ uuid }) => ids.get(hex(uuidBytes(uuid)));
  await inBatches(connection, players, 'INSERT INTO account_balances_mat (account_id, balance, version) VALUES ?', (batch) => [batch.map((player) => [idOf(player), '0.00', 0])]);

  // A player with nothing still gets an entry. It moves no money; it holds the key.
  const message = ({ name, uuid }) => `${source} import for ${name ?? uuid}`.slice(0, 255);
  await inBatches(connection, entries, 'INSERT INTO ledger_txns (message, initiator_uuid_bin, plugin_system, client_dedup_key) VALUES ?',
    (batch) => [batch.map((player) => [message(player), TREASURY, ISSUER, startingBalanceKey(player.uuid)])]);
  const funded = entries.filter(({ cents }) => cents > 0n);
  const txns = new Map((await inBatches(connection, funded, 'SELECT txn_id AS id, client_dedup_key AS dedup FROM ledger_txns WHERE client_dedup_key IN (?)',
    (batch) => [batch.map(({ uuid }) => startingBalanceKey(uuid))])).map((row) => [hex(row.dedup), row.id]));
  // Database triggers add each posting to its account's balance.
  await inBatches(connection, funded, 'INSERT INTO ledger_postings (txn_id, account_id, amount, memo) VALUES ?', (batch) => [batch.flatMap((player) => {
    const txn = txns.get(hex(startingBalanceKey(player.uuid)));
    return [[txn, issuer, toDecimal(-player.cents), message(player)], [txn, idOf(player), toDecimal(player.cents), message(player)]];
  })]);
}

/** Players whose account is missing, was not written by the import, or holds another amount. */
async function differences(connection, players) {
  const accounts = await accountsOf(connection, players);
  return players.flatMap(({ uuid, name, cents }) => {
    const account = accounts.get(hex(uuidBytes(uuid)));
    const expected = toDecimal(cents);
    return account?.imported && account.balance === expected ? [] : [{ uuid, name, expected, actual: account?.balance ?? null, imported: account?.imported ?? false }];
  });
}

/**
 * Loads a snapshot. Without `apply` it does all of the work, checks it, and
 * rolls it back, so a dry run that passes has met every constraint and trigger.
 *
 * @param skipExisting  leave players who already have an account alone instead of refusing
 */
export async function load(connection, snapshot, { apply = false, skipExisting = false, now = Math.floor(Date.now() / 1000) } = {}) {
  await requireSchema(connection);
  await connection.beginTransaction();
  try {
    const { fresh, imported, existing } = await sortPlayers(connection, snapshot.players);
    const result = { fresh, imported, existing, total: fresh.reduce((total, { cents }) => total + cents, 0n), applied: false, refused: existing.length > 0 && !skipExisting, clashes: [] };
    if (!result.refused && fresh.length) {
      const issuer = await issuerAccount(connection);
      await writeNames(connection, fresh, now);
      await writeBalances(connection, fresh, issuer.id, snapshot.source);

      const wrong = await differences(connection, fresh);
      const [[{ balance }]] = await connection.query('SELECT balance FROM account_balances_mat WHERE account_id = ?', [issuer.id]);
      const issued = BigInt(issuer.balance.replace('.', '')) - BigInt(String(balance).replace('.', ''));
      if (wrong.length || issued !== result.total) throw new Error(`The balances written do not match the snapshot (${wrong.length} accounts differ), so nothing was saved.`);

      // Treasury refuses payments to a player who shares a government account's name.
      result.clashes = (await inBatches(connection, fresh.filter(({ name, government }) => name && !government),
        "SELECT display_name AS name FROM accounts WHERE account_type = 'GOVERNMENT' AND is_archived = 0 AND display_name IN (?)",
        (batch) => [batch.map(({ name }) => name)])).map((row) => row.name);
      if (apply) {
        await connection.commit();
        result.applied = true;
      }
    }
    return result;
  } finally {
    // After a commit there is nothing left to roll back.
    await connection.rollback().catch(() => {});
  }
}

/** Compares every account in the snapshot with the database. Reads only. */
export async function verify(connection, snapshot) {
  await requireSchema(connection);
  return differences(connection, snapshot.players);
}
