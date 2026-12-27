// Turns rows read from the database into one set of figures per firm. Pure,
// like facts.mjs: source (firm-source.mjs) hands the rows in, so this runs in a
// unit test. Only a firm's own accounts are read; nothing here adds a firm's
// money to a player's or the other way round.
import { activity, partnerName, topItem } from './facts.mjs';
import { exclusionKey } from './exclude.mjs';
import { firmCategoryOf, isKnownFirmPlugin } from './firm-categories.mjs';
import { fromCents, toCents } from './format.mjs';

export const FIRM_FACTS_VERSION = 1;
/** A payment below this is not anybody's "top" anything. */
const PARTNER_FLOOR_CENTS = 100 * 100;
const NEVER = '9999-12-31';

const emptyTotals = () => ({ trades: 0, cents: 0, items: new Map() });

/**
 * Collects a season for a fixed set of firms.
 *
 * @param firms   [{ firmId, name, createdAt, proprietorAccount, accounts: [{ accountId, from, to }], team }]; `from` and `to`
 *                are the days the account was linked to the firm (`to` null while it still is), `team` is
 *                { employees, joined, staffAccounts: [accountId] }: current employees, those who joined this
 *                season, and the personal accounts of everyone employed this season except the proprietor
 * @param season  { edition, from, until, eligibleDays, fullStoryDays }
 * @param options.exclusions  [{ account, day, plugin }]: daily flows staff reversed, which are not counted at all
 */
export class FirmSeason {
  constructor(firms, season, { exclusions = [] } = {}) {
    this.season = season;
    this.exclusions = exclusions;
    this.exclusionIndex = new Map(exclusions.map((entry, index) => [exclusionKey(entry.account, entry.day, entry.plugin), index]));
    this.matched = exclusions.map(() => false);
    this.left = { rows: 0, inCents: 0, outCents: 0, txns: 0 };
    this.byAccount = new Map();
    this.byFirm = new Map();
    this.unknownPlugins = new Map();
    for (const firm of firms) {
      const state = {
        ...firm,
        in: {}, out: {}, txnsBy: {}, txns: 0, openingCents: 0,
        days: new Map(),
        pairs: new Map(),
        excludedFlows: new Set(),
        own: emptyTotals(), stock: emptyTotals(), customers: new Set(),
        accountSet: new Set(firm.accounts.map((a) => a.accountId)),
        team: { employees: 0, joined: 0, staffAccounts: [], ...(firm.team ?? {}) },
      };
      this.byFirm.set(firm.firmId, state);
      // An account can be linked to more than one firm over time, so each holds a window of days.
      for (const account of firm.accounts) {
        const windows = this.byAccount.get(account.accountId) ?? [];
        windows.push({ state, from: account.from, to: account.to ?? NEVER });
        this.byAccount.set(account.accountId, windows);
      }
    }
  }

  /** The firm an account belonged to on a day, or undefined. */
  link(accountId, day) {
    return this.byAccount.get(Number(accountId))?.find((window) => day >= window.from && day <= window.to)?.state;
  }

  /** One explorer_rollup_account_day row of a firm account. */
  addFlow(row) {
    const state = this.link(row.account_id, row.day);
    if (!state) return;
    const left = this.exclusionIndex.get(exclusionKey(Number(row.account_id), row.day, row.plugin_key));
    if (left !== undefined) {
      this.matched[left] = true;
      state.excludedFlows.add(left);
      this.left.rows += 1;
      this.left.inCents += toCents(row.inflow);
      this.left.outCents += toCents(row.outflow);
      this.left.txns += Number(row.txn_count);
      return;
    }
    const category = firmCategoryOf({
      pluginKey: row.plugin_key, taxKind: row.tax_kind, counterpartyType: row.counterparty_type, internal: Number(row.is_internal) === 1,
    });
    const inflow = toCents(row.inflow);
    const outflow = toCents(row.outflow);
    const txns = Number(row.txn_count);
    if (category === 'opening') {
      state.openingCents += inflow - outflow;
      return;
    }
    if (category === 'other' && !isKnownFirmPlugin(row.plugin_key)) {
      const key = String(row.plugin_key);
      const seen = this.unknownPlugins.get(key) ?? { rows: 0, inCents: 0, outCents: 0 };
      this.unknownPlugins.set(key, { rows: seen.rows + 1, inCents: seen.inCents + inflow, outCents: seen.outCents + outflow });
    }
    // Government payouts are money in; what went to the government through Treasury is not told as one.
    const outCategory = category === 'government' ? 'other' : category;
    state.in[category] = (state.in[category] ?? 0) + inflow;
    state.out[outCategory] = (state.out[outCategory] ?? 0) + outflow;
    state.txnsBy[category] = (state.txnsBy[category] ?? 0) + txns;
    state.txns += txns;
    const day = state.days.get(row.day) ?? { txns: 0, inflow: 0 };
    day.txns += txns;
    if (category !== 'internal') day.inflow += inflow;
    state.days.set(row.day, day);
  }

  /**
   * One counterparty of one firm account over the season:
   * { account_id, counterparty_id, account_type, inflow, outflow }. A counterparty
   * that deals with two of the firm's accounts arrives twice and is added up.
   */
  addPair(row) {
    // The pair rollup is by calendar month, which cannot be cut at the day an account changed firm. A pair
    // belongs to the firm that held the account last (the one that holds it now, or the latest window).
    const windows = this.byAccount.get(Number(row.account_id));
    const other = Number(row.counterparty_id);
    if (!windows) return;
    const owner = [...windows].sort((a, b) => (a.to === b.to ? (a.from < b.from ? -1 : 1) : (a.to < b.to ? -1 : 1))).at(-1).state;
    if (this.byAccount.get(other)?.some((window) => window.state === owner)) return;
    const link = { state: owner };
    const seen = link.state.pairs.get(other) ?? { id: other, kind: row.account_type, inCents: 0, outCents: 0 };
    seen.inCents += toCents(row.inflow);
    seen.outCents += toCents(row.outflow);
    link.state.pairs.set(other, seen);
  }

  /**
   * Sales grouped by customer, shop account, direction and item, for one day:
   * { customer, shop_account_id, direction, ident, custom, material, trades, amount }.
   * BUY is a sale the firm's shop made, SELL is the shop paying a player for stock.
   */
  addSales(row, day) {
    const state = this.link(row.shop_account_id, day);
    if (!state) return;
    const totals = row.direction === 'SELL' ? state.stock : state.own;
    const trades = Number(row.trades);
    const cents = toCents(row.amount);
    totals.trades += trades;
    totals.cents += cents;
    const item = totals.items.get(row.ident) ?? { custom: false, material: row.material, trades: 0, cents: 0 };
    item.custom = item.custom || Number(row.custom) === 1;
    item.trades += trades;
    item.cents += cents;
    totals.items.set(row.ident, item);
    if (row.direction !== 'SELL') state.customers.add(String(row.customer).toLowerCase());
  }

  /**
   * Works out each firm's partners once. Whoever works at the firm, and the
   * proprietor, are its team and not its customers or suppliers: what they move
   * in and out is their own deposits and withdrawals.
   */
  settle() {
    if (this.settled) return;
    for (const state of this.byFirm.values()) {
      const team = new Set(state.team.staffAccounts);
      if (state.proprietorAccount) team.add(state.proprietorAccount);
      state.partners = 0;
      state.payee = null;
      state.payer = null;
      state.staffPaidCents = 0;
      const staff = new Set(state.team.staffAccounts);
      for (const pair of [...state.pairs.values()].sort((a, b) => a.id - b.id)) {
        if (staff.has(pair.id)) state.staffPaidCents += pair.outCents;
        if (team.has(pair.id)) continue;
        state.partners += 1;
        const better = (best, cents) => (cents >= PARTNER_FLOOR_CENTS && (!best || cents > best.cents) ? { id: pair.id, kind: pair.kind, cents } : best);
        state.payee = better(state.payee, pair.outCents);
        state.payer = better(state.payer, pair.inCents);
      }
    }
    this.settled = true;
  }

  /** The accounts whose names are needed to tell who paid whom. */
  partnerIds() {
    this.settle();
    const ids = new Set();
    for (const state of this.byFirm.values()) {
      if (state.payee) ids.add(state.payee.id);
      if (state.payer) ids.add(state.payer.id);
    }
    return [...ids];
  }

  exclusionReport() {
    const firms = [...this.byFirm.values()].filter((state) => state.excludedFlows.size > 0).length;
    return { ...this.left, flows: this.matched.filter(Boolean).length, players: firms, matched: [...this.matched] };
  }

  /**
   * The figures for every firm that moved money in the season, with its
   * standing among those firms.
   *
   * @param nameOf  (accountId) => string | null
   */
  finish(nameOf) {
    this.settle();
    const firms = [];
    for (const state of [...this.byFirm.values()].sort((a, b) => a.firmId - b.firmId)) {
      if (state.days.size === 0) continue;
      firms.push(figures(state, this.season, nameOf));
    }
    rank(firms);
    return firms;
  }
}

function figures(state, season, nameOf) {
  const dollars = (cents) => fromCents(cents ?? 0);
  const act = activity(state.days);
  const days = state.days.size;
  const thin = days < season.fullStoryDays;
  const sum = (side) => Object.entries(side).reduce((total, [category, cents]) => (category === 'internal' ? total : total + cents), 0);
  const partner = (best) => {
    const name = best ? partnerName(nameOf(best.id)) : null;
    return name ? { name, kind: best.kind } : null;
  };
  return {
    v: FIRM_FACTS_VERSION,
    kind: 'firm',
    season: { edition: season.edition, from: season.from, until: season.until, eligibleDays: season.eligibleDays, fullStoryDays: season.fullStoryDays },
    firmId: state.firmId,
    name: state.name,
    createdAt: state.createdAt,
    accounts: state.accountSet.size,
    txns: state.txns,
    days,
    in: {
      total: dollars(sum(state.in)), shop: dollars(state.in.shop), players: dollars(state.in.players), firms: dollars(state.in.firms),
      api: dollars(state.in.api), property: dollars(state.in.property), wages: dollars(state.in.wages), government: dollars(state.in.government),
      other: dollars(state.in.other), opening: dollars(state.openingCents),
    },
    out: {
      total: dollars(sum(state.out)), shop: dollars(state.out.shop), players: dollars(state.out.players), firms: dollars(state.out.firms),
      api: dollars(state.out.api), property: dollars(state.out.property), wages: dollars(state.out.wages), taxes: dollars(state.out.taxes),
      fines: dollars(state.out.fines), other: dollars(state.out.other),
    },
    // What tax cost the firm: paid, less anything refunded.
    taxes: dollars((state.out.taxes ?? 0) - (state.in.taxes ?? 0)),
    // From the sale log, which is the only way to tell a sale from a deposit.
    shop: {
      ownSales: dollars(state.own.cents), ownTrades: state.own.trades, customers: state.customers.size,
      restock: dollars(state.stock.cents), restockTrades: state.stock.trades,
    },
    items: { bestSeller: topItem(state.own, thin) },
    firstDay: act.first,
    lastDay: act.last,
    busiestDay: act.busiest.day,
    busiestTxns: act.busiest.txns,
    streak: act.streak.length,
    streakStart: act.streak.start,
    streakEnd: act.streak.end,
    weekday: act.weekday,
    partners: state.partners,
    payee: partner(state.payee),
    payer: partner(state.payer),
    staff: { paid: dollars(state.staffPaidCents), people: state.team.staffAccounts.length },
    team: { employees: state.team.employees, joined: state.team.joined },
    ...(state.excludedFlows.size ? { excluded: { flows: state.excludedFlows.size } } : {}),
  };
}

/** SQL's RANK(): one more than the number of firms with a strictly larger value. */
function ranksBy(firms, value) {
  const sorted = firms.map(value).sort((a, b) => b - a);
  const firstAt = new Map();
  sorted.forEach((v, i) => { if (!firstAt.has(v)) firstAt.set(v, i + 1); });
  return (firm) => firstAt.get(value(firm));
}

/**
 * Standing among the firms with a recap. Raw money in is deliberately not
 * ranked: a bank's deposits would top it. Shop sales, customers and payroll are.
 */
function rank(firms) {
  const by = {
    txns: ranksBy(firms, (f) => f.txns),
    days: ranksBy(firms, (f) => f.days),
    shop: ranksBy(firms, (f) => f.shop.ownSales),
    customers: ranksBy(firms, (f) => f.shop.customers),
    staff: ranksBy(firms, (f) => f.staff.paid),
  };
  for (const f of firms) {
    f.cohort = firms.length;
    f.rank = { txns: by.txns(f), days: by.days(f), shop: by.shop(f), customers: by.customers(f), staff: by.staff(f) };
  }
}
