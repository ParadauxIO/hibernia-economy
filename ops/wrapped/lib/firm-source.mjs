// Reads a season for firms from the economy database. Every statement is a
// SELECT, cut into small pieces with a pause between them, as in source.mjs.
import { addDays } from './format.mjs';
import { FirmSeason } from './firm-facts.mjs';

export const FIRM_FLAG = 'business.wrapped';
export const FIRM_TABLE = 'business_wrapped';

const sleep = (ms) => (ms > 0 ? new Promise((resolve) => setTimeout(resolve, ms)) : Promise.resolve());

function* chunks(items, size) {
  for (let i = 0; i < items.length; i += size) yield items.slice(i, i + size);
}

/** A firm name as it may be shown, or null when there is none. */
const firmName = (name) => (typeof name === 'string' && name.trim() ? name.trim() : null);

/**
 * Firms that are not archived and have an account that was linked to them at
 * some point during the season, with the days each account was linked.
 *
 * @returns [{ firmId, name, createdAt, proprietor, proprietorAccount, accounts: [{ accountId, from, to }] }]
 */
export async function loadFirms(connection, season) {
  const end = addDays(season.until, 1);
  const [rows] = await connection.query(
    `SELECT f.firm_id, f.display_name, DATE(f.created_at) AS created, LOWER(HEX(f.proprietor_uuid_bin)) AS proprietor,
            pa.account_id AS proprietor_account, fa.account_id, DATE(fa.added_at) AS added, DATE(fa.removed_at) AS removed
       FROM firm f
       JOIN firm_accounts fa ON fa.firm_id = f.firm_id
       LEFT JOIN accounts pa ON pa._personal_owner = f.proprietor_uuid_bin
      WHERE f.is_archived = 0 AND fa.added_at < ? AND (fa.removed_at IS NULL OR fa.removed_at >= ?)
      ORDER BY f.firm_id, fa.account_id`,
    [`${end} 00:00:00`, `${season.from} 00:00:00`]);
  const firms = new Map();
  for (const row of rows) {
    const name = firmName(row.display_name);
    if (!name) continue;
    const firm = firms.get(Number(row.firm_id)) ?? {
      firmId: Number(row.firm_id), name, createdAt: row.created, proprietor: row.proprietor,
      proprietorAccount: row.proprietor_account === null ? null : Number(row.proprietor_account), accounts: [],
    };
    firm.accounts.push({ accountId: Number(row.account_id), from: row.added, to: row.removed });
    firms.set(firm.firmId, firm);
  }
  return [...firms.values()];
}

/**
 * Who works at each firm: the count now, how many joined this season, and the
 * personal accounts of everyone employed during it other than the proprietor.
 * Fills in `team` on each firm.
 */
export async function loadTeams(connection, firms, season, { batch = 500, pauseMs = 0 } = {}) {
  const end = addDays(season.until, 1);
  const byId = new Map(firms.map((firm) => [firm.firmId, firm]));
  for (const firm of firms) firm.team = { employees: 0, joined: 0, staffAccounts: [] };
  for (const ids of chunks(firms.map((f) => f.firmId), batch)) {
    const [rows] = await connection.query(
      `SELECT e.firm_id, LOWER(HEX(e.player_uuid_bin)) AS player, e.joined_at >= ? AS joined_this_season, e.left_at IS NULL AS current, a.account_id
         FROM firm_employee e
         LEFT JOIN accounts a ON a._personal_owner = e.player_uuid_bin
        WHERE e.firm_id IN (?) AND e.joined_at < ? AND (e.left_at IS NULL OR e.left_at >= ?)`,
      [`${season.from} 00:00:00`, ids, `${end} 00:00:00`, `${season.from} 00:00:00`]);
    const staff = new Map();
    for (const row of rows) {
      const firm = byId.get(Number(row.firm_id));
      if (Number(row.current) === 1) {
        firm.team.employees += 1;
        if (Number(row.joined_this_season) === 1) firm.team.joined += 1;
      }
      if (row.account_id !== null && row.player !== firm.proprietor) {
        const set = staff.get(firm.firmId) ?? new Set();
        set.add(Number(row.account_id));
        staff.set(firm.firmId, set);
      }
    }
    for (const [firmId, set] of staff) byId.get(firmId).team.staffAccounts = [...set].sort((a, b) => a - b);
    await sleep(pauseMs);
  }
}

/**
 * Reads everything a season needs for the firms and returns their figures.
 *
 * @param options.batch     accounts per statement
 * @param options.pauseMs   wait between statements
 * @param options.progress  (label, done, total) => void
 * @param options.exclusions  [{ account, day, plugin }] daily flows to leave out
 */
export async function readFirmSeason(connection, season, firms, { batch = 500, pauseMs = 50, progress = () => {}, exclusions = [] } = {}) {
  const collected = new FirmSeason(firms, season, { exclusions });
  const accountIds = firms.flatMap((firm) => firm.accounts.map((a) => a.accountId));
  const batches = [...chunks(accountIds, batch)];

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
    for (const row of rows) collected.addPair(row);
    progress('counterparties', done += 1, batches.length);
    await sleep(pauseMs);
  }

  // The sale log, a day at a time through idx_cs_time, restricted to firm accounts (EXISTS, so an account with two firm_accounts rows does not double its sales) so that only firm shops travel.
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
          AND EXISTS (SELECT 1 FROM firm_accounts fa WHERE fa.account_id = s.shop_account_id)
        GROUP BY s.customer_uuid_bin, s.shop_account_id, s.direction, IF(s.item_custom = 0, s.material, s.item_key)`,
      [`${day} 00:00:00`, `${addDays(day, 1)} 00:00:00`]);
    for (const row of rows) collected.addSales(row, day);
    progress('shop sales', done += 1, days.length);
    await sleep(pauseMs);
  }

  const names = new Map();
  for (const ids of chunks(collected.partnerIds(), 1000)) {
    const [rows] = await connection.query(
      `SELECT a.account_id, a.display_name, p.current_name, f.display_name AS firm_name
         FROM accounts a
         LEFT JOIN economy_players p ON p.player_uuid_bin = a._personal_owner
         LEFT JOIN firm_accounts fa ON fa.account_id = a.account_id AND fa.removed_at IS NULL
         LEFT JOIN firm f ON f.firm_id = fa.firm_id
        WHERE a.account_id IN (?)`,
      [ids]);
    for (const row of rows) names.set(Number(row.account_id), row.firm_name ?? row.current_name ?? row.display_name ?? null);
    await sleep(pauseMs);
  }

  return { firms: collected.finish((accountId) => names.get(accountId) ?? null), unknownPlugins: collected.unknownPlugins, excluded: collected.exclusionReport() };
}
