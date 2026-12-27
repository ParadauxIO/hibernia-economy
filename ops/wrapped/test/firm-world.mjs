// A small made-up set of firms, used the way world.mjs is: the unit tests feed
// it straight into the figures, and the integration test inserts it into a
// real schema and reads it back through the script's SQL. Both must agree.
//
// What a query has to leave out is in here on purpose: an archived firm, a firm
// with only the balance it carried over, an account unlinked before the season
// began, an account's money after it was unlinked, owners' deposits, a bank that
// only passes money through, transfers between a firm's own accounts, and
// someone who works at one firm shopping at another.
import { FirmSeason } from '../lib/firm-facts.mjs';
import { addDays } from '../lib/format.mjs';
import { COVERAGE, SEASON } from './world.mjs';

export { COVERAGE, SEASON };

const uuid = (n) => `${'0'.repeat(12)}4000b000${String(n).padStart(12, '0')}`;
export const OWNER = uuid(21);
export const WORKER = uuid(22);
export const FORMER = uuid(23);
export const CUSTOMER = uuid(24);
export const BANKER = uuid(25);
export const NEWCOMER = uuid(26);

export const ACME = 801;
export const BETA = 802;
export const RIVER = 803;
export const TINY = 804;
const days = (from, n) => Array.from({ length: n }, (_, i) => addDays(from, i));

export function firmWorld() {
  const players = [
    { uuid: OWNER, name: 'Olive', accountId: 7001 },
    { uuid: WORKER, name: 'Wren', accountId: 7002 },
    { uuid: FORMER, name: 'Fern', accountId: 7003 },
    { uuid: CUSTOMER, name: 'Cass', accountId: 7004 },
    { uuid: BANKER, name: 'Bank Bot', accountId: 7005 },
    { uuid: NEWCOMER, name: 'Nia', accountId: 7006 },
  ].map((p) => ({ ...p, firstSeen: '2026-01-01 00:00:00', lastSeen: '2026-12-20 00:00:00' }));
  const firms = [
    // The firm's name is written by a player, so it carries markup on purpose.
    { id: ACME, name: '<red>Acme Goods', proprietor: OWNER, createdAt: '2026-01-10 10:00:00', archived: 0 },
    { id: BETA, name: 'Beta Supplies', proprietor: CUSTOMER, createdAt: '2026-02-01 10:00:00', archived: 0 },
    { id: RIVER, name: 'River Bank', proprietor: BANKER, createdAt: '2026-01-05 10:00:00', archived: 0 },
    { id: TINY, name: 'Tiny Trade', proprietor: NEWCOMER, createdAt: '2026-12-01 10:00:00', archived: 0 },
    { id: 805, name: 'Closed Down', proprietor: OWNER, createdAt: '2026-01-10 10:00:00', archived: 1 },
    { id: 806, name: 'Sleeping Partners', proprietor: OWNER, createdAt: '2026-01-10 10:00:00', archived: 0 },
    { id: 807, name: 'Before Our Time', proprietor: OWNER, createdAt: '2025-01-10 10:00:00', archived: 0 },
  ];
  const accounts = [
    ...players.map((p) => ({ id: p.accountId, type: 'PERSONAL', owner: p.uuid, name: p.name })),
    { id: 7101, type: 'BUSINESS', owner: OWNER, name: 'Acme Goods Corporate Account' },
    { id: 7102, type: 'BUSINESS', owner: OWNER, name: 'Acme Goods Reserve' },
    { id: 7201, type: 'BUSINESS', owner: CUSTOMER, name: 'Beta Supplies Corporate Account' },
    { id: 7301, type: 'BUSINESS', owner: BANKER, name: 'River Bank Corporate Account' },
    { id: 7401, type: 'BUSINESS', owner: NEWCOMER, name: 'Tiny Trade Corporate Account' },
    { id: 7501, type: 'BUSINESS', owner: OWNER, name: 'Closed Down Corporate Account' },
    { id: 7601, type: 'BUSINESS', owner: OWNER, name: 'Sleeping Partners Corporate Account' },
    { id: 7701, type: 'BUSINESS', owner: OWNER, name: 'Before Our Time Corporate Account' },
    { id: 9100, type: 'GOVERNMENT', owner: uuid(900), name: 'Department of Justice' },
  ];
  const firmAccounts = [
    { firm: ACME, account: 7101, addedAt: '2026-01-10 10:00:00', removedAt: null },
    // Linked for the first half of the season: what it moves after it is unlinked is not Acme's.
    { firm: ACME, account: 7102, addedAt: '2026-01-10 10:00:00', removedAt: '2026-07-01 00:00:00' },
    { firm: BETA, account: 7201, addedAt: '2026-02-01 10:00:00', removedAt: null },
    { firm: RIVER, account: 7301, addedAt: '2026-01-05 10:00:00', removedAt: null },
    { firm: TINY, account: 7401, addedAt: '2026-12-01 10:00:00', removedAt: null },
    { firm: 805, account: 7501, addedAt: '2026-01-10 10:00:00', removedAt: null },
    { firm: 806, account: 7601, addedAt: '2026-01-10 10:00:00', removedAt: null },
    { firm: 807, account: 7701, addedAt: '2025-01-10 10:00:00', removedAt: '2026-02-01 00:00:00' },
  ];
  const employees = [
    { firm: ACME, player: OWNER, joinedAt: '2026-01-10 10:00:00', leftAt: null },
    { firm: ACME, player: WORKER, joinedAt: '2026-05-01 09:00:00', leftAt: null },
    { firm: ACME, player: FORMER, joinedAt: '2026-03-05 09:00:00', leftAt: '2026-08-01 09:00:00' },
    { firm: ACME, player: BANKER, joinedAt: '2025-06-01 09:00:00', leftAt: '2026-02-01 09:00:00' },
    { firm: BETA, player: CUSTOMER, joinedAt: '2026-02-01 10:00:00', leftAt: null },
    { firm: BETA, player: OWNER, joinedAt: '2026-06-01 10:00:00', leftAt: null },
  ];

  const flow = (accountId, day, pluginKey, more = {}) => ({
    account_id: accountId, day, plugin_key: pluginKey, tax_kind: more.tax ?? '', counterparty_type: more.with ?? '', is_internal: more.internal ? 1 : 0,
    inflow: (more.in ?? 0).toFixed(2), outflow: (more.out ?? 0).toFixed(2), txn_count: more.txns ?? 1,
  });
  const flows = [
    // Acme: forty days of shop takings, an owner's deposit and withdrawals, wages to a worker, taxes and a fine.
    ...days('2026-10-01', 40).map((day) => flow(7101, day, 'ChestShop', { with: 'PERSONAL', in: 250, txns: 3 })),
    flow(7101, '2026-10-02', 'BusinessPlugin', { with: 'PERSONAL', in: 5000 }),
    flow(7101, '2026-10-03', 'BusinessPlugin', { with: 'PERSONAL', out: 800 }),
    flow(7101, '2026-10-04', 'BusinessPlugin', { with: 'PERSONAL', out: 3000, txns: 4 }),
    flow(7101, '2026-10-05', 'ChestShop', { with: 'GOVERNMENT', out: 50 }),
    flow(7101, '2026-10-06', 'business', { with: 'GOVERNMENT', out: 200 }),
    flow(7101, '2026-10-07', 'treasury', { tax: 'fine', with: 'GOVERNMENT', out: 100 }),
    flow(7101, '2026-10-08', 'treasury', { tax: 'income', with: 'GOVERNMENT', in: 20 }),
    flow(7101, '2026-10-09', '', { with: 'PERSONAL', in: 7000 }),
    flow(7101, '2026-10-10', 'BusinessPlugin', { with: 'BUSINESS', internal: true, out: 1000 }),
    flow(7101, '2026-03-01', 'TreasuryIngest', { with: 'GOVERNMENT', in: 20000 }),
    flow(7101, '2026-10-11', 'mysteryplugin', { in: 3 }),
    flow(7101, '2026-02-20', 'ChestShop', { with: 'PERSONAL', in: 99999, txns: 50 }),
    flow(7102, '2026-06-30', 'BusinessPlugin', { with: 'BUSINESS', internal: true, in: 1000 }),
    flow(7102, '2026-07-15', 'ChestShop', { with: 'PERSONAL', in: 99999 }),
    // Beta: twelve days of payments with other firms and players, and a supplier relationship with Acme.
    ...days('2026-11-01', 12).map((day) => flow(7201, day, 'BusinessPlugin', { with: 'BUSINESS', in: 400, out: 100 })),
    flow(7201, '2026-11-20', 'BusinessPlugin', { with: 'PERSONAL', in: 600 }),
    // A government payout in, and something sent to the government the other way.
    flow(7201, '2026-11-22', 'Treasury-Core', { with: 'GOVERNMENT', in: 800, out: 50 }),
    // River Bank: money that only passes through, over ten days, in the bank's own REST API calls.
    ...days('2026-11-10', 10).map((day) => flow(7301, day, 'rest-api', { with: 'PERSONAL', in: 50000, out: 48000, txns: 20 })),
    // Tiny Trade: one day, in its first month.
    flow(7401, '2026-12-10', 'BusinessPlugin', { with: 'PERSONAL', in: 500 }),
    // An archived firm, a firm with only its opening balance, and an account unlinked before the season.
    flow(7501, '2026-11-01', 'ChestShop', { with: 'PERSONAL', in: 900 }),
    flow(7601, '2026-03-01', 'TreasuryIngest', { with: 'GOVERNMENT', in: 5000 }),
    flow(7701, '2026-11-01', 'ChestShop', { with: 'PERSONAL', in: 900 }),
  ];

  const pair = (accountId, counterpartyId, month, inflow, outflow, txns = 1) => ({
    account_id: accountId, counterparty_id: counterpartyId, month, inflow: inflow.toFixed(2), outflow: outflow.toFixed(2), txn_count: txns,
  });
  const pairs = [
    pair(7101, 7001, '2026-10-01', 5000, 800),       // the proprietor: a deposit and a withdrawal, never a customer
    pair(7101, 7002, '2026-10-01', 0, 3000, 4),      // an employee: payroll, and not a supplier either
    pair(7101, 7003, '2026-10-01', 0, 400),          // a former employee, this season
    pair(7101, 7004, '2026-10-01', 1500, 0, 12),     // the biggest customer, over two months
    pair(7101, 7004, '2026-11-01', 900, 0, 8),
    pair(7101, 7102, '2026-10-01', 0, 1000),         // its own other account
    pair(7101, 7201, '2026-10-01', 150, 9000, 2),    // a supplier that is a firm
    pair(7101, 7005, '2026-11-01', 60, 0, 2),        // below the floor for a "top" anything
    pair(7101, 7004, '2026-02-01', 99999, 0),        // before the season
    pair(7102, 7101, '2026-06-01', 1000, 0),
    pair(7201, 7101, '2026-10-01', 9000, 150, 2),
    pair(7201, 7004, '2026-11-01', 600, 0, 1),
    pair(7301, 7005, '2026-11-01', 500000, 480000, 200),
    pair(7401, 7006, '2026-12-01', 500, 0),
  ];

  const sale = (at, direction, customer, shopAccount, material, total, more = {}) => ({
    at, direction, customer, shopAccount, material, total: total.toFixed(2),
    itemKey: more.key ?? material.toLowerCase(), custom: more.custom ? 1 : 0,
  });
  const sales = [
    ...Array.from({ length: 25 }, (_, i) => sale(`2026-10-05 10:${String(i).padStart(2, '0')}:00`, 'BUY', CUSTOMER, 7101, 'DIAMOND', 100)),
    sale('2026-10-06 10:00:00', 'BUY', WORKER, 7101, 'BREAD', 30),
    sale('2026-12-20 23:59:59', 'BUY', NEWCOMER, 7101, 'BREAD', 30),
    ...Array.from({ length: 6 }, (_, i) => sale(`2026-11-03 12:0${i}:00`, 'SELL', FORMER, 7101, 'IRON_INGOT', 250)),
    // A sale at a personal shop is not a firm's, and neither is a sale on either side of the season.
    sale('2026-10-05 11:00:00', 'BUY', CUSTOMER, 7004, 'EMERALD', 5000),
    sale('2026-02-28 23:59:59', 'BUY', CUSTOMER, 7101, 'EMERALD', 77777),
    sale('2026-12-21 00:00:00', 'BUY', CUSTOMER, 7101, 'EMERALD', 77777),
    // The account's sales after it was unlinked from Acme.
    sale('2026-07-02 10:00:00', 'BUY', CUSTOMER, 7102, 'EMERALD', 4444),
  ];
  return { players, firms, accounts, firmAccounts, employees, flows, pairs, sales };
}

/** The figures for the world worked out without a database: the same filters the SQL applies, written again in JavaScript. */
export function collectFirms(w, season = SEASON, { exclusions = [] } = {}) {
  const end = addDays(season.until, 1);
  const day = (stamp) => stamp?.slice(0, 10) ?? null;
  const playerOf = new Map(w.players.map((p) => [p.uuid, p]));
  const list = [];
  for (const f of w.firms.filter((firm) => !firm.archived)) {
    const linked = w.firmAccounts.filter((fa) => fa.firm === f.id && fa.addedAt < `${end} 00:00:00` && (fa.removedAt === null || fa.removedAt >= `${season.from} 00:00:00`));
    if (!linked.length) continue;
    const staff = new Set();
    let employees = 0;
    let joined = 0;
    for (const e of w.employees.filter((x) => x.firm === f.id && x.joinedAt < `${end} 00:00:00` && (x.leftAt === null || x.leftAt >= `${season.from} 00:00:00`))) {
      if (e.leftAt === null) {
        employees += 1;
        if (e.joinedAt >= `${season.from} 00:00:00`) joined += 1;
      }
      if (e.player !== f.proprietor) staff.add(playerOf.get(e.player).accountId);
    }
    list.push({
      firmId: f.id, name: f.name, createdAt: day(f.createdAt), proprietor: f.proprietor, proprietorAccount: playerOf.get(f.proprietor)?.accountId ?? null,
      accounts: linked.map((fa) => ({ accountId: fa.account, from: day(fa.addedAt), to: day(fa.removedAt) })),
      team: { employees, joined, staffAccounts: [...staff].sort((a, b) => a - b) },
    });
  }
  const collected = new FirmSeason(list, season, { exclusions });
  const own = new Set(list.flatMap((f) => f.accounts.map((a) => a.accountId)));
  const typeOf = new Map(w.accounts.map((a) => [a.id, a.type]));

  for (const row of w.flows) if (own.has(row.account_id) && row.day >= season.from && row.day <= season.until) collected.addFlow(row);

  const grouped = new Map();
  for (const row of w.pairs) {
    const type = typeOf.get(row.counterparty_id);
    if (!own.has(row.account_id) || row.month < `${season.from.slice(0, 7)}-01` || row.month > `${season.until.slice(0, 7)}-01`) continue;
    if ((type !== 'PERSONAL' && type !== 'BUSINESS') || row.counterparty_id === row.account_id) continue;
    const key = `${row.account_id}:${row.counterparty_id}`;
    const sum = grouped.get(key) ?? { account_id: row.account_id, counterparty_id: row.counterparty_id, account_type: type, inflow: 0, outflow: 0 };
    sum.inflow += Number(row.inflow);
    sum.outflow += Number(row.outflow);
    grouped.set(key, sum);
  }
  for (const sum of grouped.values()) collected.addPair({ ...sum, inflow: sum.inflow.toFixed(2), outflow: sum.outflow.toFixed(2) });

  const firmAccountIds = new Set(w.firmAccounts.map((fa) => fa.account));
  const sold = new Map();
  for (const s of w.sales) {
    if (s.at < `${season.from} 00:00:00` || s.at >= `${end} 00:00:00` || !firmAccountIds.has(s.shopAccount)) continue;
    const ident = s.custom ? s.itemKey : s.material;
    const key = `${s.at.slice(0, 10)}:${s.customer}:${s.shopAccount}:${s.direction}:${ident}`;
    const sum = sold.get(key) ?? { day: s.at.slice(0, 10), customer: s.customer.toUpperCase(), shop_account_id: s.shopAccount, direction: s.direction, ident, custom: s.custom, material: s.material, trades: 0, amount: 0 };
    sum.trades += 1;
    sum.amount += Number(s.total);
    sold.set(key, sum);
  }
  for (const sum of sold.values()) collected.addSales({ ...sum, amount: sum.amount.toFixed(2) }, sum.day);

  const firmNames = new Map(w.firmAccounts.filter((fa) => fa.removedAt === null).map((fa) => [fa.account, w.firms.find((f) => f.id === fa.firm).name]));
  const names = new Map(w.accounts.map((a) => [a.id, a.type === 'PERSONAL' ? playerOf.get(a.owner).name : a.name]));
  return {
    list, firms: collected.finish((accountId) => firmNames.get(accountId) ?? names.get(accountId) ?? null),
    unknownPlugins: collected.unknownPlugins, excluded: collected.exclusionReport(),
  };
}

export const firmFactsOf = (firms, id) => firms.find((f) => f.firmId === id);

/** Inserts the world into a migrated schema, on a connection whose session is UTC. */
export async function seedFirms(connection, w, coverage = COVERAGE) {
  const many = async (sql, rows) => {
    if (rows.length) await connection.query(sql, [rows]);
  };
  const bin = (hex) => Buffer.from(hex, 'hex');
  await many('INSERT INTO economy_players (player_uuid_bin, current_name, first_seen, last_seen) VALUES ?', w.players.map((p) => [bin(p.uuid), p.name, p.firstSeen, p.lastSeen]));
  await many('INSERT INTO accounts (account_id, account_type, owner_uuid_bin, display_name) VALUES ?',
    w.accounts.map((a) => [a.id, a.type, bin(a.owner), a.type === 'PERSONAL' ? null : a.name]));
  await many('INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin, is_archived, created_at) VALUES ?',
    w.firms.map((f) => [f.id, f.name, bin(f.proprietor), f.archived, f.createdAt]));
  await many('INSERT INTO firm_accounts (firm_id, account_id, added_at, removed_at) VALUES ?', w.firmAccounts.map((fa) => [fa.firm, fa.account, fa.addedAt, fa.removedAt]));
  await many('INSERT INTO firm_role (role_id, firm_id, name, rank_order) VALUES ?', w.firms.map((f) => [f.id, f.id, 'Staff', 1]));
  await many('INSERT INTO firm_employee (firm_id, player_uuid_bin, role_id, joined_at, left_at, removed_by_uuid_bin) VALUES ?',
    w.employees.map((e) => [e.firm, bin(e.player), e.firm, e.joinedAt, e.leftAt, e.leftAt ? bin(OWNER) : null]));
  await many('INSERT INTO explorer_rollup_account_day (account_id, day, plugin_key, tax_kind, counterparty_type, is_internal, inflow, outflow, txn_count) VALUES ?',
    w.flows.map((r) => [r.account_id, r.day, r.plugin_key, r.tax_kind, r.counterparty_type, r.is_internal, r.inflow, r.outflow, r.txn_count]));
  await many('INSERT INTO explorer_rollup_pair_month (account_id, counterparty_id, month, inflow, outflow, txn_count) VALUES ?',
    w.pairs.map((r) => [r.account_id, r.counterparty_id, r.month, r.inflow, r.outflow, r.txn_count]));
  await many('INSERT INTO explorer_rollup_coverage (job, from_day, to_day, history_complete) VALUES ?',
    ['account_day', 'pair_month'].map((job) => [job, coverage.from, coverage.to, coverage.complete ? 1 : 0]));
  await many(
    `INSERT INTO chestshop_sale (occurred_at, direction, customer_uuid_bin, shop_account_id, material, item_key, item_name, item_custom, quantity, unit_price, total_price)
     VALUES ?`,
    w.sales.map((s) => [s.at, s.direction, bin(s.customer), s.shopAccount, s.material, s.itemKey, s.material, s.custom, 1, s.total, s.total]));
}

/**
 * A quiet full-story firm with nothing remarkable, for tests that change one thing at a time.
 * Nested sections are merged, so `{ shop: { ownTrades: 40 } }` changes only that.
 */
export function plainFirm(overrides = {}) {
  const base = {
    v: 1, kind: 'firm', season: SEASON, firmId: 900, name: 'Quill & Co', createdAt: '2026-01-05', accounts: 1,
    txns: 40, days: 20,
    in: { total: 0, shop: 0, players: 0, firms: 0, api: 0, property: 0, wages: 0, government: 0, other: 0, opening: 0 },
    out: { total: 0, shop: 0, players: 0, firms: 0, api: 0, property: 0, wages: 0, taxes: 0, fines: 0, other: 0 },
    taxes: 0,
    shop: { ownSales: 0, ownTrades: 0, customers: 0, restock: 0, restockTrades: 0 },
    items: { bestSeller: null },
    firstDay: '2026-06-01', lastDay: '2026-06-20', busiestDay: '2026-06-03', busiestTxns: 5,
    streak: 3, streakStart: '2026-06-01', streakEnd: '2026-06-03', weekday: 'Monday',
    partners: 0, payee: null, payer: null, staff: { paid: 0, people: 0 }, team: { employees: 0, joined: 0 },
    cohort: 1000, rank: { txns: 500, days: 500, shop: 500, customers: 500, staff: 500 },
  };
  const merged = { ...base, ...overrides };
  for (const section of ['in', 'out', 'shop', 'items', 'staff', 'team', 'rank']) merged[section] = { ...base[section], ...overrides[section] };
  return merged;
}
