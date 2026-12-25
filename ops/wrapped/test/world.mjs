// A small made-up server, used two ways: the unit tests feed it straight into
// the figures, and the integration test inserts it into a real schema and reads
// it back through the script's SQL. Both must arrive at the same figures.
//
// Everything a query has to leave out is in here on purpose: rows outside the
// season, players seen too long ago, a player who has never logged in, a revoked
// fine, a government counterparty, a firm account that was unlinked.
import { Season } from '../lib/facts.mjs';
import { addDays, shownName } from '../lib/format.mjs';

export const SEASON = { edition: 2026, from: '2026-03-01', until: '2026-12-20', eligibleDays: 90, fullStoryDays: 7 };
/** What the rollups say they cover; a season asked for from 1 January is moved up to this start. */
export const COVERAGE = { from: '2026-03-01', to: '2026-12-21', complete: true };

const uuid = (n) => `${'0'.repeat(12)}4000a000${String(n).padStart(12, '0')}`;

export const ADA = uuid(1);
export const BRAM = uuid(2);
export const CLEO = uuid(3);
export const DOV = uuid(4);
export const EVE = uuid(5);
export const FINN = uuid(6);
export const SHOP = uuid(7);
export const EDGE = uuid(8);
export const LATE = uuid(9);
export const NEWB = uuid(10);
export const GHOST = uuid(11);
const GOVERNMENT = uuid(900);

const days = (from, n) => Array.from({ length: n }, (_, i) => addDays(from, i));

export function world() {
  const players = [
    // name, uuid, personal account, first seen, last seen
    { uuid: ADA, name: 'Ada', accountId: 9001, firstSeen: '2026-01-10 12:00:00', lastSeen: '2026-12-20 18:00:00' },
    { uuid: BRAM, name: 'Bram', accountId: 9002, firstSeen: '2026-04-15 09:30:00', lastSeen: '2026-12-19 23:59:59' },
    { uuid: CLEO, name: 'Cleo', accountId: 9003, firstSeen: '2026-12-10 20:00:00', lastSeen: '2026-12-20 23:59:59' },
    // Eligible, but no money ever moved: no recap.
    { uuid: DOV, name: 'Dov', accountId: 9004, firstSeen: '2026-02-01 00:00:00', lastSeen: '2026-12-01 00:00:00' },
    // Busy in May, not seen since June: not eligible.
    { uuid: EVE, name: 'Eve', accountId: 9005, firstSeen: '2026-02-01 00:00:00', lastSeen: '2026-06-01 00:00:00' },
    // Nothing but the balance carried over when the ledger opened: no recap.
    { uuid: FINN, name: 'Finn', accountId: 9006, firstSeen: '2026-01-05 00:00:00', lastSeen: '2026-12-15 00:00:00' },
    // A player whose name is an ordinary word in every brief.
    { uuid: SHOP, name: 'Shop', accountId: 9007, firstSeen: '2026-02-01 00:00:00', lastSeen: '2026-12-20 00:00:00' },
    // Last seen on the first instant that still counts, and one second too early.
    { uuid: EDGE, name: 'Edge', accountId: 9008, firstSeen: '2026-02-01 00:00:00', lastSeen: '2026-09-22 00:00:00' },
    { uuid: LATE, name: 'Late', accountId: 9009, firstSeen: '2026-02-01 00:00:00', lastSeen: '2026-09-21 23:59:59' },
    // First seen after the season ended.
    { uuid: NEWB, name: 'Newb', accountId: 9010, firstSeen: '2026-12-21 00:30:00', lastSeen: '2026-12-21 00:30:00' },
    // Never logged in: the row was back-filled in October under the placeholder name V17 gives, the hex of the UUID.
    // Money has moved on the account all the same, and it is Shop's biggest customer.
    { uuid: GHOST, name: GHOST.toUpperCase(), accountId: 9011, firstSeen: '2026-10-26 17:02:21', lastSeen: '2026-10-26 17:02:21' },
  ];
  const accounts = [
    ...players.map((p) => ({ id: p.accountId, type: 'PERSONAL', owner: p.uuid, name: p.name })),
    { id: 9050, type: 'BUSINESS', owner: ADA, name: 'Acme Corporate Account' },
    { id: 9051, type: 'BUSINESS', owner: ADA, name: 'Old Depot Corporate Account' },
    { id: 9100, type: 'GOVERNMENT', owner: GOVERNMENT, name: 'Department of Justice' },
  ];
  // The firm's name is written by a player, so it carries markup on purpose.
  const firms = [{ id: 901, name: '<red>Acme', proprietor: ADA }];
  const firmAccounts = [
    { firm: 901, account: 9050, removedAt: null },
    { firm: 901, account: 9051, removedAt: '2026-05-01 00:00:00' },
  ];

  const flow = (accountId, day, pluginKey, more = {}) => ({
    account_id: accountId, day, plugin_key: pluginKey, tax_kind: more.tax ?? '', counterparty_type: more.with ?? '', is_internal: more.internal ? 1 : 0,
    inflow: (more.in ?? 0).toFixed(2), outflow: (more.out ?? 0).toFixed(2), txn_count: more.txns ?? 1,
  });
  const flows = [
    // Ada: forty days of shop income in a row, a week of wages in March, a move to her own firm and a payment to a depot.
    ...days('2026-10-01', 40).map((day) => flow(9001, day, 'chestshop', { with: 'PERSONAL', in: 250, txns: 3 })),
    ...days('2026-03-02', 5).map((day) => flow(9001, day, 'treasury-salary', { with: 'GOVERNMENT', in: 100 })),
    flow(9001, '2026-10-01', 'treasury-core', { with: 'BUSINESS', internal: true, out: 5000 }),
    flow(9001, '2026-10-02', 'treasury-core', { with: 'BUSINESS', out: 900 }),
    flow(9001, '2026-10-03', 'mysteryplugin', { in: 7 }),
    flow(9001, '2026-03-01', 'treasuryingest', { with: 'SYSTEM', in: 12000 }),
    flow(9001, '2026-02-20', 'chestshop', { with: 'PERSONAL', in: 99999, txns: 50 }),
    // Bram: sixty paydays, income tax on each with one refund, two fines, two shopping trips and a payment to a firm.
    ...days('2026-09-01', 60).map((day) => flow(9002, day, 'treasury-salary', { with: 'GOVERNMENT', in: 80 })),
    ...days('2026-09-01', 60).map((day) => flow(9002, day, 'treasury', { tax: 'income', with: 'GOVERNMENT', out: 10, in: day === '2026-10-30' ? 25 : 0 })),
    flow(9002, '2026-10-10', 'treasury', { tax: 'fine', with: 'GOVERNMENT', out: 300 }),
    flow(9002, '2026-10-20', 'treasury', { tax: 'fine', with: 'GOVERNMENT', out: 300 }),
    flow(9002, '2026-10-05', 'chestshop', { with: 'PERSONAL', out: 2540, txns: 26 }),
    flow(9002, '2026-11-04', 'chestshop', { with: 'PERSONAL', out: 9200, txns: 2 }),
    flow(9002, '2026-10-12', 'treasury-core', { with: 'BUSINESS', out: 12000 }),
    flow(9002, '2026-12-21', 'treasury-salary', { with: 'GOVERNMENT', in: 80 }),
    // Cleo: two days in December, the second of them the last day of the season.
    flow(9003, '2026-12-12', 'essentials', { with: 'PERSONAL', in: 500 }),
    flow(9003, '2026-12-20', 'chestshop', { with: 'PERSONAL', out: 60, txns: 2 }),
    flow(9005, '2026-05-05', 'chestshop', { with: 'PERSONAL', in: 5000, txns: 9 }),
    flow(9006, '2026-03-01', 'treasuryingest', { with: 'SYSTEM', in: 2000 }),
    // Shop: ten paydays, a restock and two sales.
    ...days('2026-11-01', 10).map((day) => flow(9007, day, 'treasury-salary', { with: 'GOVERNMENT', in: 50 })),
    flow(9007, '2026-11-03', 'chestshop', { with: 'PERSONAL', out: 600, txns: 6 }),
    flow(9007, '2026-11-04', 'chestshop', { with: 'PERSONAL', in: 9200, txns: 2 }),
    // Edge: one day, the first of the season.
    flow(9008, '2026-03-01', 'essentials', { with: 'PERSONAL', in: 40, out: 15, txns: 2 }),
    flow(9009, '2026-09-20', 'essentials', { with: 'PERSONAL', in: 40 }),
    flow(9010, '2026-12-21', 'essentials', { with: 'PERSONAL', in: 500 }),
    ...days('2026-11-01', 9).map((day) => flow(9011, day, 'essentials', { with: 'PERSONAL', out: 2000 })),
  ];

  const pair = (accountId, counterpartyId, month, inflow, outflow, txns = 1) => ({
    account_id: accountId, counterparty_id: counterpartyId, month, inflow: inflow.toFixed(2), outflow: outflow.toFixed(2), txn_count: txns,
  });
  const pairs = [
    pair(9001, 9050, '2026-10-01', 0, 5000),        // her own firm: never her top payee
    pair(9001, 9051, '2026-10-01', 0, 900),         // an unlinked business account
    pair(9001, 9002, '2026-10-01', 2000, 0, 20),    // Bram's shopping, over two months
    pair(9001, 9002, '2026-11-01', 500, 0, 5),
    pair(9001, 9003, '2026-12-01', 60, 0, 2),       // below the floor for a "top" anything
    pair(9001, 9002, '2026-02-01', 99999, 0),       // before the season
    pair(9002, 9050, '2026-10-01', 150, 12000, 2),
    pair(9002, 9001, '2026-10-01', 0, 2500, 25),
    pair(9002, 9007, '2026-11-01', 0, 9200, 2),
    pair(9002, 9100, '2026-10-01', 0, 1200, 62),    // the government is not a trading partner
    pair(9002, 9050, '2026-02-01', 0, 99999),       // before the season
    pair(9003, 9001, '2026-12-01', 0, 60, 2),         // the last month of the season
    pair(9008, 9004, '2026-03-01', 40, 0),            // the first
    pair(9007, 9001, '2026-11-01', 0, 600, 6),
    pair(9007, 9002, '2026-11-01', 9200, 0, 2),
    pair(9007, 9011, '2026-11-01', 18000, 0, 9),      // the biggest payer by far, and nameless
    pair(9011, 9007, '2026-11-01', 0, 18000, 9),
  ];

  const fine = (id, debtor, amount, issuedAt, revoked = false) => ({ id, debtor, amount: amount.toFixed(2), issuedAt, revoked });
  const fines = [
    fine(1, 9002, 300, '2026-10-10 14:00:00.000'),
    fine(2, 9002, 300, '2026-10-20 14:00:00.000'),
    fine(3, 9002, 500, '2026-10-21 14:00:00.000', true),
    fine(4, 9002, 700, '2026-02-10 14:00:00.000'),
    fine(5, 9002, 900, '2026-12-21 00:00:00.000'),
    fine(6, null, 111, '2026-10-22 14:00:00.000'),
  ];

  const sale = (at, direction, customer, shopAccount, material, total, more = {}) => ({
    at, direction, customer, shopAccount, material, total: total.toFixed(2),
    itemKey: more.key ?? material.toLowerCase(), custom: more.custom ? 1 : 0,
  });
  const sales = [
    // Bram buys diamonds at Ada's shop, and one stick from an admin shop that belongs to nobody.
    ...Array.from({ length: 25 }, (_, i) => sale(`2026-10-05 10:${String(i).padStart(2, '0')}:00`, 'BUY', BRAM, 9001, 'DIAMOND', 100)),
    sale('2026-10-05 23:59:59', 'BUY', BRAM, null, 'STICK', 40),
    // Cleo buys bread from Ada in the first and the last second of the season's last day.
    sale('2026-12-20 00:00:00', 'BUY', CLEO, 9001, 'BREAD', 30),
    sale('2026-12-20 23:59:59', 'BUY', CLEO, 9001, 'BREAD', 30),
    // Edge buys an apple in the season's first second.
    sale('2026-03-01 00:00:00', 'BUY', EDGE, null, 'APPLE', 15),
    // Ada sells iron to Shop's shop: Ada supplies, Shop restocks.
    ...Array.from({ length: 6 }, (_, i) => sale(`2026-11-03 12:0${i}:00`, 'SELL', ADA, 9007, 'IRON_INGOT', 100)),
    // A custom item is the biggest thing Shop ever sold, so Shop has no best seller to name.
    sale('2026-11-04 09:00:00', 'BUY', BRAM, 9007, 'PAPER', 9000, { key: 'paper#banknote', custom: true }),
    sale('2026-11-04 09:05:00', 'BUY', BRAM, 9007, 'COBBLESTONE', 200),
    // Outside the season on both sides.
    sale('2026-02-28 23:59:59', 'BUY', BRAM, 9001, 'EMERALD', 77777),
    sale('2026-12-21 00:00:00', 'BUY', BRAM, 9001, 'EMERALD', 77777),
  ];
  return { players, accounts, firms, firmAccounts, flows, pairs, fines, sales };
}

/**
 * The figures for the world, worked out without a database: the same filters
 * the SQL applies, written again in JavaScript.
 */
export function collect(w, season = SEASON) {
  const end = addDays(season.until, 1);
  const cohort = w.players
    .filter((p) => p.lastSeen >= `${addDays(end, -season.eligibleDays)} 00:00:00` && p.firstSeen < `${end} 00:00:00`)
    .filter((p) => shownName(p.name) !== null)
    .map((p) => ({ uuid: p.uuid, accountId: p.accountId, name: p.name, firstSeen: p.firstSeen.slice(0, 10), lastSeen: p.lastSeen.slice(0, 10) }));
  const collected = new Season(cohort, season);
  const inCohort = new Set(cohort.map((p) => p.accountId));
  const typeOf = new Map(w.accounts.map((a) => [a.id, a.type]));
  const firmById = new Map(w.firms.map((f) => [f.id, f]));
  const firms = new Map(w.firmAccounts.filter((fa) => fa.removedAt === null)
    .map((fa) => [fa.account, { name: firmById.get(fa.firm).name, proprietor: firmById.get(fa.firm).proprietor }]));
  const firmOf = (accountId) => firms.get(accountId);

  for (const row of w.flows) if (inCohort.has(row.account_id) && row.day >= season.from && row.day <= season.until) collected.addFlow(row);

  const grouped = new Map();
  for (const row of w.pairs) {
    const type = typeOf.get(row.counterparty_id);
    if (!inCohort.has(row.account_id) || row.month < `${season.from.slice(0, 7)}-01` || row.month > `${season.until.slice(0, 7)}-01`) continue;
    if (type !== 'PERSONAL' && type !== 'BUSINESS') continue;
    const key = `${row.account_id}:${row.counterparty_id}`;
    const sum = grouped.get(key) ?? { account_id: row.account_id, counterparty_id: row.counterparty_id, account_type: type, inflow: 0, outflow: 0 };
    sum.inflow += Number(row.inflow);
    sum.outflow += Number(row.outflow);
    grouped.set(key, sum);
  }
  for (const sum of grouped.values()) collected.addPair({ ...sum, inflow: sum.inflow.toFixed(2), outflow: sum.outflow.toFixed(2) }, firmOf);

  const fined = new Map();
  for (const f of w.fines) {
    if (f.revoked || f.debtor === null || f.issuedAt < `${season.from} 00:00:00` || f.issuedAt >= `${end} 00:00:00`) continue;
    const sum = fined.get(f.debtor) ?? { debtor_account_id: f.debtor, fines: 0, total: 0 };
    sum.fines += 1;
    sum.total += Number(f.amount);
    fined.set(f.debtor, sum);
  }
  for (const sum of fined.values()) collected.addFines({ ...sum, total: sum.total.toFixed(2) });

  const sold = new Map();
  for (const s of w.sales) {
    if (s.at < `${season.from} 00:00:00` || s.at >= `${end} 00:00:00`) continue;
    const ident = s.custom ? s.itemKey : s.material;
    const key = `${s.customer}:${s.shopAccount}:${s.direction}:${ident}`;
    const sum = sold.get(key) ?? { customer: s.customer.toUpperCase(), shop_account_id: s.shopAccount, direction: s.direction, ident, custom: s.custom, material: s.material, trades: 0, amount: 0 };
    sum.trades += 1;
    sum.amount += Number(s.total);
    sold.set(key, sum);
  }
  for (const sum of sold.values()) collected.addSales({ ...sum, amount: sum.amount.toFixed(2) });

  const names = new Map(w.accounts.map((a) => [a.id, a.type === 'PERSONAL' ? w.players.find((p) => p.uuid === a.owner).name : a.name]));
  const players = collected.finish((accountId) => firmOf(accountId)?.name ?? names.get(accountId) ?? null);
  return { cohort, players, unknownPlugins: collected.unknownPlugins };
}

/** One player's figures from a collected world. */
export const factsOf = (players, id) => players.find((p) => p.uuid === id);

/** Inserts the world into a migrated schema, on a connection whose session is UTC. */
export async function seed(connection, w, coverage = COVERAGE) {
  const many = async (sql, rows) => {
    if (rows.length) await connection.query(sql, [rows]);
  };
  await many('INSERT INTO economy_players (player_uuid_bin, current_name, first_seen, last_seen) VALUES ?',
    w.players.map((p) => [Buffer.from(p.uuid, 'hex'), p.name, p.firstSeen, p.lastSeen]));
  await many('INSERT INTO accounts (account_id, account_type, owner_uuid_bin, display_name) VALUES ?',
    w.accounts.map((a) => [a.id, a.type, Buffer.from(a.owner, 'hex'), a.type === 'PERSONAL' ? null : a.name]));
  await many('INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin) VALUES ?', w.firms.map((f) => [f.id, f.name, Buffer.from(f.proprietor, 'hex')]));
  await many('INSERT INTO firm_accounts (firm_id, account_id, removed_at) VALUES ?', w.firmAccounts.map((fa) => [fa.firm, fa.account, fa.removedAt]));
  await many('INSERT INTO explorer_rollup_account_day (account_id, day, plugin_key, tax_kind, counterparty_type, is_internal, inflow, outflow, txn_count) VALUES ?',
    w.flows.map((r) => [r.account_id, r.day, r.plugin_key, r.tax_kind, r.counterparty_type, r.is_internal, r.inflow, r.outflow, r.txn_count]));
  await many('INSERT INTO explorer_rollup_pair_month (account_id, counterparty_id, month, inflow, outflow, txn_count) VALUES ?',
    w.pairs.map((r) => [r.account_id, r.counterparty_id, r.month, r.inflow, r.outflow, r.txn_count]));
  await many('INSERT INTO explorer_rollup_coverage (job, from_day, to_day, history_complete) VALUES ?',
    ['account_day', 'pair_month'].map((job) => [job, coverage.from, coverage.to, coverage.complete ? 1 : 0]));
  // A fine points at the ledger transaction that collected it.
  const issuer = Buffer.from(w.players[0].uuid, 'hex');
  for (const f of w.fines) {
    const [txn] = await connection.query('INSERT INTO ledger_txns (message, initiator_uuid_bin, plugin_system) VALUES (?, ?, ?)', ['Fine', issuer, 'treasury']);
    await connection.query(
      'INSERT INTO government_fines (fine_id, debtor_account_id, gov_account_id, amount, reason, txn_id, issued_by_uuid_bin, issued_at, revoked) VALUES (?, ?, 9100, ?, ?, ?, ?, ?, ?)',
      [f.id, f.debtor, f.amount, 'Test fine', txn.insertId, issuer, f.issuedAt, f.revoked ? 1 : 0]);
  }
  await many(
    `INSERT INTO chestshop_sale (occurred_at, direction, customer_uuid_bin, shop_account_id, material, item_key, item_name, item_custom, quantity, unit_price, total_price)
     VALUES ?`,
    w.sales.map((s) => [s.at, s.direction, Buffer.from(s.customer, 'hex'), s.shopAccount, s.material, s.itemKey, s.material, s.custom, 1, s.total, s.total]));
}

/**
 * A quiet full-story player with nothing remarkable, for tests that change one
 * thing at a time. Nested sections are merged, so `{ in: { wages: 900 } }`
 * changes only the wages.
 */
export function plainFacts(overrides = {}) {
  const base = {
    v: 1, season: SEASON, uuid: uuid(500), accountId: 9500, name: 'Quill', firstSeen: '2026-01-05', lastSeen: '2026-12-20',
    txns: 40, days: 20, paydays: 0, jobTxns: 0,
    in: { total: 0, wages: 0, shop: 0, property: 0, business: 0, crime: 0, jobs: 0, transfers: 0, api: 0, other: 0, opening: 0 },
    out: { total: 0, shop: 0, property: 0, business: 0, crime: 0, jobs: 0, transfers: 0, api: 0, taxes: 0, fines: 0, other: 0 },
    taxes: 0,
    shop: { ownSales: 0, ownTrades: 0, restock: 0, supplied: 0, suppliedTrades: 0, spend: 0, spendTrades: 0 },
    items: { bestSeller: null, supplied: null, bought: null },
    fines: null,
    firstDay: '2026-06-01', lastDay: '2026-06-20', busiestDay: '2026-06-03', busiestTxns: 5, bestDay: null, bestDayIncome: 0,
    streak: 3, streakStart: '2026-06-01', streakEnd: '2026-06-03', weekday: 'Monday',
    partners: 0, payee: null, payer: null,
    cohort: 1000,
    rank: { txns: 500, days: 500, total: 500, wagesAmount: 500, wages: 500, shop: 500, jobs: 500, business: 500, taxes: 500, fines: 500 },
  };
  const merged = { ...base, ...overrides };
  for (const section of ['in', 'out', 'shop', 'items', 'rank']) merged[section] = { ...base[section], ...overrides[section] };
  return merged;
}

/** A small repeatable random source, so a failing case can be run again. */
export function randomSource(seed) {
  let state = seed >>> 0;
  return () => {
    state = (state + 0x6d2b79f5) >>> 0;
    let t = state;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}
