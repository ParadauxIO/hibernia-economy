// Turns rows read from the database into one set of figures per player. Pure:
// the rows are handed in by source.mjs, so everything here runs in a unit test.
import { categoryOf, isKnownPlugin } from './categories.mjs';
import { exclusionKey } from './exclude.mjs';
import { addDays, fromCents, shownName, toCents, usableItem, weekdayOf } from './format.mjs';

export const FACTS_VERSION = 1;

const WEEK = ['Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday', 'Sunday'];
/** A payment below this is not anybody's "top" anything. */
const PARTNER_FLOOR_CENTS = 100 * 100;
const PLAYER_TYPES = new Set(['PERSONAL', 'BUSINESS']);

const emptyTotals = () => ({ trades: 0, cents: 0, items: new Map() });

/**
 * A trading partner's name as it is shown, or null when there is none to show.
 * Business accounts not linked to a firm carry the firm's name with a suffix.
 */
export const partnerName = (name) => (typeof name === 'string' ? shownName(name.replace(/ Corporate Account$/, '')) : null);

/**
 * Collects a season for a fixed set of players.
 *
 * @param cohort  [{ uuid, accountId, name, firstSeen, lastSeen }]; uuid is 32 lower-case hex characters, the dates ISO days
 * @param season  { edition, from, until, eligibleDays, fullStoryDays }
 * @param options.exclusions  [{ account, day, plugin }]: daily flows staff reversed, which are not counted at all
 */
export class Season {
  constructor(cohort, season, { exclusions = [] } = {}) {
    this.season = season;
    this.exclusions = exclusions;
    this.exclusionIndex = new Map(exclusions.map((entry, index) => [exclusionKey(entry.account, entry.day, entry.plugin), index]));
    this.matched = exclusions.map(() => false);
    this.left = { rows: 0, inCents: 0, outCents: 0, txns: 0 };
    this.byAccount = new Map();
    this.byUuid = new Map();
    this.unknownPlugins = new Map();
    for (const player of cohort) {
      const state = {
        ...player,
        in: {}, out: {}, txnsBy: {}, txns: 0, openingCents: 0,
        days: new Map(),
        partners: 0, payee: null, payer: null,
        fines: null,
        excludedFlows: new Set(),
        sales: { c0: emptyTotals(), c1: emptyTotals(), s0: emptyTotals(), s1: emptyTotals() },
      };
      this.byAccount.set(player.accountId, state);
      this.byUuid.set(player.uuid, state);
    }
  }

  /** One explorer_rollup_account_day row. */
  addFlow(row) {
    const state = this.byAccount.get(Number(row.account_id));
    if (!state) return;
    const left = this.exclusionIndex.get(exclusionKey(state.accountId, row.day, row.plugin_key));
    if (left !== undefined) {
      // Dropped before anything else sees it, so no total, day, streak or unknown-plugin count carries a trace of it.
      this.matched[left] = true;
      state.excludedFlows.add(left);
      this.left.rows += 1;
      this.left.inCents += toCents(row.inflow);
      this.left.outCents += toCents(row.outflow);
      this.left.txns += Number(row.txn_count);
      return;
    }
    const category = categoryOf({
      pluginKey: row.plugin_key, taxKind: row.tax_kind, counterpartyType: row.counterparty_type, internal: Number(row.is_internal) === 1,
    });
    const inflow = toCents(row.inflow);
    const outflow = toCents(row.outflow);
    const txns = Number(row.txn_count);
    if (category === 'opening') {
      // A balance carried over when the ledger opened: not income, and not a day the player did anything.
      state.openingCents += inflow - outflow;
      return;
    }
    if (category === 'other' && !isKnownPlugin(row.plugin_key)) {
      const key = String(row.plugin_key);
      const seen = this.unknownPlugins.get(key) ?? { rows: 0, inCents: 0, outCents: 0 };
      this.unknownPlugins.set(key, { rows: seen.rows + 1, inCents: seen.inCents + inflow, outCents: seen.outCents + outflow });
    }
    state.in[category] = (state.in[category] ?? 0) + inflow;
    state.out[category] = (state.out[category] ?? 0) + outflow;
    state.txnsBy[category] = (state.txnsBy[category] ?? 0) + txns;
    state.txns += txns;
    const day = state.days.get(row.day) ?? { txns: 0, inflow: 0 };
    day.txns += txns;
    if (category !== 'internal') day.inflow += inflow;
    state.days.set(row.day, day);
  }

  /**
   * One counterparty of one player over the season:
   * { account_id, counterparty_id, account_type, inflow, outflow }. Must be
   * called once per pair, which is how source.mjs groups them.
   *
   * @param firmOf  (accountId) => { name, proprietor } | undefined, for accounts that belong to a firm
   */
  addPair(row, firmOf) {
    const state = this.byAccount.get(Number(row.account_id));
    const other = Number(row.counterparty_id);
    if (!state || other === state.accountId || !PLAYER_TYPES.has(row.account_type)) return;
    state.partners += 1;
    // Paying your own firm, or being paid by it, is moving your own money about.
    if (firmOf(other)?.proprietor === state.uuid) return;
    const candidate = (best, cents) => (cents >= PARTNER_FLOOR_CENTS && (!best || cents > best.cents || (cents === best.cents && other < best.id))
      ? { id: other, kind: row.account_type, cents } : best);
    state.payee = candidate(state.payee, toCents(row.outflow));
    state.payer = candidate(state.payer, toCents(row.inflow));
  }

  /** One player's fines over the season: { debtor_account_id, fines, total }. */
  addFines(row) {
    const state = this.byAccount.get(Number(row.debtor_account_id));
    if (state && Number(row.fines) > 0) state.fines = { count: Number(row.fines), cents: toCents(row.total) };
  }

  /**
   * Sales grouped by customer, shop account, direction and item:
   * { customer, shop_account_id, direction, ident, custom, material, trades, amount }.
   * The same row can count for two players: the customer, and whoever's
   * personal account owns the shop.
   */
  addSales(row) {
    const trades = Number(row.trades);
    const cents = toCents(row.amount);
    const record = (state, key) => {
      const totals = state.sales[key];
      totals.trades += trades;
      totals.cents += cents;
      const item = totals.items.get(row.ident) ?? { custom: false, material: row.material, trades: 0, cents: 0 };
      item.custom = item.custom || Number(row.custom) === 1;
      item.trades += trades;
      item.cents += cents;
      totals.items.set(row.ident, item);
    };
    // As a customer: BUY is spending in a shop, SELL is selling items to one.
    const customer = this.byUuid.get(String(row.customer).toLowerCase());
    if (customer) record(customer, row.direction === 'BUY' ? 'c1' : 'c0');
    // As the shop: BUY is a sale the shop made, SELL is the shop paying for stock.
    const shop = row.shop_account_id === null ? undefined : this.byAccount.get(Number(row.shop_account_id));
    if (shop) record(shop, row.direction === 'SELL' ? 's1' : 's0');
  }

  /** The accounts whose names are needed to tell who paid whom. */
  partnerIds() {
    const ids = new Set();
    for (const state of this.byAccount.values()) {
      if (state.payee) ids.add(state.payee.id);
      if (state.payer) ids.add(state.payer.id);
    }
    return [...ids];
  }

  /** What was left out: counts only, and which entries matched anything. */
  exclusionReport() {
    const players = [...this.byAccount.values()].filter((state) => state.excludedFlows.size > 0).length;
    return { ...this.left, flows: this.matched.filter(Boolean).length, players, matched: [...this.matched] };
  }

  /**
   * The figures for every player who moved money in the season, with their
   * standing among those players.
   *
   * @param nameOf  (accountId) => string | null: the firm's or player's name for a partner account
   */
  finish(nameOf) {
    const players = [];
    for (const state of this.byAccount.values()) {
      if (state.days.size === 0) continue;
      players.push(figures(state, this.season, nameOf));
    }
    rank(players);
    return players;
  }
}

export function activity(days) {
  const ordered = [...days.entries()].sort((a, b) => (a[0] < b[0] ? -1 : 1));
  let busiest = null;
  let best = null;
  let streak = { length: 0, start: null, end: null };
  let run = { length: 0, start: null, end: null };
  const byWeekday = new Map();
  for (const [day, value] of ordered) {
    if (!busiest || value.txns > busiest.txns) busiest = { day, txns: value.txns };
    if (!best || value.inflow > best.inflow) best = { day, inflow: value.inflow };
    run = run.end && addDays(run.end, 1) === day ? { length: run.length + 1, start: run.start, end: day } : { length: 1, start: day, end: day };
    // Of two runs of the same length the later one is told: it is the one the player remembers.
    if (run.length >= streak.length) streak = run;
    const weekday = weekdayOf(day);
    byWeekday.set(weekday, (byWeekday.get(weekday) ?? 0) + value.txns);
  }
  const weekday = WEEK.reduce((top, name) => ((byWeekday.get(name) ?? 0) > (byWeekday.get(top) ?? 0) ? name : top), WEEK[0]);
  return { first: ordered[0][0], last: ordered.at(-1)[0], busiest, best, streak, weekday: byWeekday.get(weekday) ? weekday : null };
}

/**
 * The item that really was the biggest by money over everything on one side of
 * the till. When that is a custom item it cannot be named, so there is no top
 * item at all rather than a runner-up dressed up as the winner.
 */
export function topItem(totals, thin) {
  if (!totals.items.size) return null;
  const [ident, top] = [...totals.items.entries()]
    .sort((a, b) => b[1].cents - a[1].cents || b[1].trades - a[1].trades || (a[0] < b[0] ? -1 : 1))[0];
  if (top.custom || ident !== top.material || !usableItem(top.material)) return null;
  const share = totals.cents > 0 ? top.cents / totals.cents : 0;
  if (top.cents < (thin ? 50 : 100) * 100 || share < 0.1) return null;
  return { material: top.material, share: Math.round(share * 1000) / 1000 };
}

function figures(state, season, nameOf) {
  const dollars = (cents) => fromCents(cents ?? 0);
  const act = activity(state.days);
  const days = state.days.size;
  const thin = days < season.fullStoryDays;
  const sum = (side) => Object.entries(side).reduce((total, [category, cents]) => (category === 'internal' ? total : total + cents), 0);
  // A top partner who cannot be named is not replaced by the runner-up: there is no line about them at all.
  const partner = (best) => {
    const name = best ? partnerName(nameOf(best.id)) : null;
    return name ? { name, kind: best.kind } : null;
  };
  const { c0, c1, s0, s1 } = state.sales;
  return {
    v: FACTS_VERSION,
    // Kept with the figures so a later step reads them the way they were built, whatever its own options are.
    season: { edition: season.edition, from: season.from, until: season.until, eligibleDays: season.eligibleDays, fullStoryDays: season.fullStoryDays },
    uuid: state.uuid,
    accountId: state.accountId,
    name: state.name,
    firstSeen: state.firstSeen,
    lastSeen: state.lastSeen,
    txns: state.txns,
    days,
    paydays: state.txnsBy.wages ?? 0,
    jobTxns: state.txnsBy.jobs ?? 0,
    in: {
      total: dollars(sum(state.in)), wages: dollars(state.in.wages), shop: dollars(state.in.shop), property: dollars(state.in.property),
      business: dollars(state.in.business), crime: dollars(state.in.crime), jobs: dollars(state.in.jobs), transfers: dollars(state.in.transfers),
      api: dollars(state.in.api), other: dollars(state.in.other), opening: dollars(state.openingCents),
    },
    out: {
      total: dollars(sum(state.out)), shop: dollars(state.out.shop), property: dollars(state.out.property), business: dollars(state.out.business),
      crime: dollars(state.out.crime), jobs: dollars(state.out.jobs), transfers: dollars(state.out.transfers), api: dollars(state.out.api),
      taxes: dollars(state.out.taxes), fines: dollars(state.out.fines), other: dollars(state.out.other),
    },
    // What tax cost them: paid, less anything refunded.
    taxes: dollars((state.out.taxes ?? 0) - (state.in.taxes ?? 0)),
    // From the sale log: the ledger's shop category cannot tell a player's own shop from selling to someone else's.
    shop: {
      ownSales: dollars(s0.cents), ownTrades: s0.trades, restock: dollars(s1.cents),
      supplied: dollars(c0.cents), suppliedTrades: c0.trades,
      spend: dollars(c1.cents), spendTrades: c1.trades,
    },
    items: { bestSeller: topItem(s0, thin), supplied: topItem(c0, thin), bought: topItem(c1, thin) },
    fines: state.fines ? { count: state.fines.count, total: dollars(state.fines.cents) } : null,
    firstDay: act.first,
    lastDay: act.last,
    busiestDay: act.busiest.day,
    busiestTxns: act.busiest.txns,
    bestDay: act.best.inflow > 0 ? act.best.day : null,
    bestDayIncome: dollars(act.best.inflow),
    streak: act.streak.length,
    streakStart: act.streak.start,
    streakEnd: act.streak.end,
    weekday: act.weekday,
    partners: state.partners,
    payee: partner(state.payee),
    payer: partner(state.payer),
    // Only for players something was left out for, and only a count: the facts are stored where Treasury can read them.
    ...(state.excludedFlows.size ? { excluded: { flows: state.excludedFlows.size } } : {}),
  };
}

/** SQL's RANK(): one more than the number of players with a strictly larger value. */
function ranksBy(players, value) {
  const sorted = players.map(value).sort((a, b) => b - a);
  const firstAt = new Map();
  sorted.forEach((v, i) => { if (!firstAt.has(v)) firstAt.set(v, i + 1); });
  return (player) => firstAt.get(value(player));
}

function rank(players) {
  const by = {
    txns: ranksBy(players, (p) => p.txns),
    days: ranksBy(players, (p) => p.days),
    paydays: ranksBy(players, (p) => p.paydays),
    total: ranksBy(players, (p) => p.in.total),
    wagesAmount: ranksBy(players, (p) => p.in.wages),
    shop: ranksBy(players, (p) => p.in.shop),
    jobs: ranksBy(players, (p) => p.in.jobs),
    business: ranksBy(players, (p) => p.in.business),
    taxes: ranksBy(players, (p) => p.taxes),
    fines: ranksBy(players, (p) => p.fines?.total ?? 0),
  };
  for (const p of players) {
    p.cohort = players.length;
    p.rank = {
      txns: by.txns(p), days: by.days(p), total: by.total(p), wagesAmount: by.wagesAmount(p),
      // Standing as an employee: the better of what they were paid and how often.
      wages: Math.min(by.wagesAmount(p), by.paydays(p)),
      shop: by.shop(p), jobs: by.jobs(p), business: by.business(p), taxes: by.taxes(p), fines: by.fines(p),
    };
  }
}
