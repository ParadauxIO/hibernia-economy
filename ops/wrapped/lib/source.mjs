// Reads a season from the economy database. Every statement is a SELECT, and
// the heavy ones are cut into small pieces with a pause between them, because
// production's buffer pool is small and the game is using it at the same time.
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import { addDays, shownName } from './format.mjs';
import { Season } from './facts.mjs';

export const FLAG = 'treasury.wrapped';
const ROLLUP_JOBS = ['account_day', 'pair_month'];

const sleep = (ms) => (ms > 0 ? new Promise((resolve) => setTimeout(resolve, ms)) : Promise.resolve());

function* chunks(items, size) {
  for (let i = 0; i < items.length; i += size) yield items.slice(i, i + size);
}

/**
 * The MySQL driver is the Explorer's: ops/ has no dependencies of its own, so
 * this needs `npm ci` to have been run in economy-explorer.
 */
function driver() {
  const explorer = fileURLToPath(new URL('../../../economy-explorer/package.json', import.meta.url));
  try {
    return createRequire(explorer)('mysql2/promise');
  } catch {
    throw new Error('The MySQL driver is missing. Run `npm ci` in economy-explorer first.');
  }
}

export async function connect(env = process.env) {
  if (!env.DB_HOST || !env.DB_NAME || !env.DB_USERNAME) throw new Error('DB_HOST, DB_NAME and DB_USERNAME are required.');
  const connection = await driver().createConnection({
    host: env.DB_HOST, port: Number(env.DB_PORT ?? 3306), database: env.DB_NAME, user: env.DB_USERNAME, password: env.DB_PASSWORD,
    connectTimeout: 10_000, charset: 'utf8mb4', dateStrings: true, supportBigNumbers: true,
    // MariaDB tells the driver that a column with a JSON_VALID check is JSON, and the driver would
    // hand it back parsed. The stored text is what gets compared and written back, so ask for that.
    jsonStrings: true,
  });
  // Days are UTC days everywhere in the rollups, so this session speaks UTC. READ COMMITTED
  // keeps each statement to its own snapshot instead of pinning one for the whole run.
  await connection.query("SET SESSION time_zone = '+00:00'");
  await connection.query('SET SESSION TRANSACTION ISOLATION LEVEL READ COMMITTED');
  await connection.query('SET SESSION max_statement_time = 120');
  await connection.query('SET SESSION innodb_lock_wait_timeout = 10');
  return { connection, target: `${env.DB_HOST}:${env.DB_PORT ?? 3306}/${env.DB_NAME}` };
}

export async function tableExists(connection, table = 'treasury_wrapped') {
  const [rows] = await connection.query('SELECT 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?', [table]);
  return rows.length === 1;
}

/** { registered, enabled } for the release flag. */
export async function flagState(connection, flag = FLAG) {
  const [rows] = await connection.query('SELECT enabled FROM feature_flags WHERE name = ?', [flag]);
  return { registered: rows.length === 1, enabled: rows.length === 1 && Number(rows[0].enabled) === 1 };
}

/** What the Explorer's rollups cover, by job: { from, to, complete }. */
export async function rollupCoverage(connection) {
  const [rows] = await connection.query('SELECT job, from_day, to_day, history_complete FROM explorer_rollup_coverage WHERE job IN (?)', [ROLLUP_JOBS]);
  return new Map(rows.map((row) => [row.job, { from: row.from_day, to: row.to_day, complete: Number(row.history_complete) === 1 }]));
}

/**
 * Settles the first day of the season and checks the rollups cover all of it.
 * A season cannot start before the ledger does, so when the rollups say their
 * history is complete the season starts where they start.
 *
 * @returns { from } or throws with the reason the season cannot be built yet
 */
export function settleSeason({ from, until }, coverage) {
  let start = from;
  for (const job of ROLLUP_JOBS) {
    const covered = coverage.get(job);
    if (!covered) throw new Error(`The Explorer rollup "${job}" has no coverage yet, so there is nothing to build from.`);
    if (covered.to < until) throw new Error(`The Explorer rollup "${job}" only reaches ${covered.to}; --until ${until} is not covered yet.`);
    if (covered.from > start) {
      if (!covered.complete) throw new Error(`The Explorer rollup "${job}" is still backfilling (it reaches back to ${covered.from}, and the season starts ${start}).`);
      start = covered.from;
    }
  }
  if (start > until) throw new Error(`The season would start (${start}) after it ends (${until}).`);
  return { from: start };
}

/**
 * Players seen within `eligibleDays` of the end of the season who have a
 * personal account. Firm, government and system accounts are never anybody's
 * recap: a firm's money is not its owner's.
 *
 * A player still stored under a placeholder name has not logged in since their
 * row was made, so their last_seen is the day the row was written and not a
 * visit. They are counted in `unnamed` and left out.
 *
 * @returns { cohort, unnamed }
 */
export async function loadCohort(connection, season) {
  const end = addDays(season.until, 1);
  const [rows] = await connection.query(
    `SELECT LOWER(HEX(p.player_uuid_bin)) AS uuid, p.current_name AS name,
            DATE(p.first_seen) AS first_seen, DATE(p.last_seen) AS last_seen, a.account_id
       FROM economy_players p
       JOIN accounts a ON a._personal_owner = p.player_uuid_bin
      WHERE p.last_seen >= ? AND p.first_seen < ?`,
    [`${addDays(end, -season.eligibleDays)} 00:00:00`, `${end} 00:00:00`]);
  const cohort = rows.filter((row) => shownName(row.name) !== null)
    .map((row) => ({ uuid: row.uuid, accountId: Number(row.account_id), name: row.name, firstSeen: row.first_seen, lastSeen: row.last_seen }));
  return { cohort, unnamed: rows.length - cohort.length };
}

/**
 * Reads everything a season needs for the cohort and returns its figures.
 *
 * @param options.batch     accounts per statement
 * @param options.pauseMs   wait between statements
 * @param options.progress  (label, done, total) => void
 * @param options.exclusions  [{ account, day, plugin }] daily flows to leave out
 */
export async function readSeason(connection, season, cohort, { batch = 500, pauseMs = 50, progress = () => {}, exclusions = [] } = {}) {
  const collected = new Season(cohort, season, { exclusions });
  const accountIds = cohort.map((player) => player.accountId);
  const batches = [...chunks(accountIds, batch)];
  const end = addDays(season.until, 1);

  // Who owns which firm account, to tell a payment to someone else from a payment to yourself.
  const [firmRows] = await connection.query(
    `SELECT fa.account_id, f.display_name, LOWER(HEX(f.proprietor_uuid_bin)) AS proprietor
       FROM firm_accounts fa JOIN firm f ON f.firm_id = fa.firm_id
      WHERE fa.removed_at IS NULL`);
  const firms = new Map(firmRows.map((row) => [Number(row.account_id), { name: row.display_name, proprietor: row.proprietor }]));
  const firmOf = (accountId) => firms.get(accountId);

  let done = 0;
  for (const ids of batches) {
    const [rows] = await connection.query(
      `SELECT account_id, day, plugin_key, tax_kind, counterparty_type, is_internal, inflow, outflow, txn_count
         FROM explorer_rollup_account_day
        WHERE account_id IN (?) AND day >= ? AND day <= ?`,
      [ids, season.from, season.until]);
    for (const row of rows) collected.addFlow(row);
    progress('daily flows', done += 1, batches.length);
    await sleep(pauseMs);
  }

  // Counterparties are kept by calendar month, so the first and last months count whole.
  const firstMonth = `${season.from.slice(0, 7)}-01`;
  const lastMonth = `${season.until.slice(0, 7)}-01`;
  done = 0;
  for (const ids of batches) {
    const [rows] = await connection.query(
      `SELECT m.account_id, m.counterparty_id, ca.account_type, SUM(m.inflow) AS inflow, SUM(m.outflow) AS outflow
         FROM explorer_rollup_pair_month m
         JOIN accounts ca ON ca.account_id = m.counterparty_id
        WHERE m.account_id IN (?) AND m.month >= ? AND m.month <= ?
          AND ca.account_type IN ('PERSONAL', 'BUSINESS') AND m.counterparty_id <> m.account_id
        GROUP BY m.account_id, m.counterparty_id, ca.account_type`,
      [ids, firstMonth, lastMonth]);
    for (const row of rows) collected.addPair(row, firmOf);
    progress('counterparties', done += 1, batches.length);
    await sleep(pauseMs);
  }

  const [fineRows] = await connection.query(
    `SELECT debtor_account_id, COUNT(*) AS fines, SUM(amount) AS total
       FROM government_fines
      WHERE revoked = 0 AND debtor_account_id IS NOT NULL AND issued_at >= ? AND issued_at < ?
      GROUP BY debtor_account_id`,
    [`${season.from} 00:00:00`, `${end} 00:00:00`]);
  for (const row of fineRows) collected.addFines(row);

  // The sale log is the big one (a gigabyte in production), so it is read a day at a
  // time through idx_cs_time and grouped by the server before it travels.
  const days = [];
  for (let day = season.from; day <= season.until; day = addDays(day, 1)) days.push(day);
  done = 0;
  for (const day of days) {
    const [rows] = await connection.query(
      `SELECT HEX(s.customer_uuid_bin) AS customer, s.shop_account_id, s.direction,
              IF(s.item_custom = 0, s.material, s.item_key) AS ident,
              MAX(s.item_custom) AS custom, MIN(s.material) AS material,
              COUNT(*) AS trades, SUM(s.total_price) AS amount
         FROM chestshop_sale s
        WHERE s.occurred_at >= ? AND s.occurred_at < ?
        GROUP BY s.customer_uuid_bin, s.shop_account_id, s.direction, IF(s.item_custom = 0, s.material, s.item_key)`,
      [`${day} 00:00:00`, `${addDays(day, 1)} 00:00:00`]);
    for (const row of rows) collected.addSales(row);
    progress('shop sales', done += 1, days.length);
    await sleep(pauseMs);
  }

  const names = new Map();
  for (const ids of chunks(collected.partnerIds(), 1000)) {
    const [rows] = await connection.query(
      `SELECT a.account_id, a.display_name, p.current_name
         FROM accounts a LEFT JOIN economy_players p ON p.player_uuid_bin = a._personal_owner
        WHERE a.account_id IN (?)`,
      [ids]);
    for (const row of rows) names.set(Number(row.account_id), row.current_name ?? row.display_name ?? null);
    await sleep(pauseMs);
  }
  const nameOf = (accountId) => firmOf(accountId)?.name ?? names.get(accountId) ?? null;

  return { players: collected.finish(nameOf), unknownPlugins: collected.unknownPlugins, excluded: collected.exclusionReport() };
}
