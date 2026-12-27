// From one player's figures to what the recap says about them: a persona, how
// big their season was, the figures that may be quoted, and the brief a language
// model is given. Pure functions; nothing here reads a database or the network.
import { createHash } from 'node:crypto';
import { count, dayMonth, daysBetween, itemLabel, money } from './format.mjs';

/** Players with fewer active days than this get the short recap and the fixed lines. */
export const DEFAULT_FULL_STORY_DAYS = 7;

/** The figures plus what follows from the season's dates. */
export function derive(facts, season) {
  return {
    ...facts,
    thin: facts.days < season.fullStoryDays,
    streakLive: facts.streak > 0 && daysBetween(facts.streakEnd, season.until) <= 1,
    joinedThisSeason: daysBetween(season.from, facts.firstSeen) >= 3,
    newcomer: daysBetween(facts.firstSeen, season.until) <= 30,
    away: daysBetween(facts.lastSeen, season.until) > 30,
    shortVisit: daysBetween(facts.firstSeen, facts.lastSeen) <= 14,
  };
}

export const seasonDays = (season) => daysBetween(season.from, season.until) + 1;

// ── standing on the server ────────────────────────────────────────────────

export function tier(rank, cohort, value = 1) {
  // Everyone with nothing shares one rank, which can still sit in the top part of the server.
  if (!(value > 0)) return null;
  if (rank <= 3) return 'podium';
  if (rank <= 10) return 'top-ten';
  if (rank <= cohort * 0.01) return 'top-one-percent';
  if (rank <= cohort * 0.05) return 'top-five-percent';
  return null;
}

// Deliberately free of digits and number words, so any number in a caption is the model's own.
const TIER_PHRASE = {
  podium: 'on the server-wide podium',
  'top-ten': 'among the very best on the whole server',
  'top-one-percent': 'far ahead of almost everyone',
};
export const ELITE = Object.keys(TIER_PHRASE);

function rankBonus(rank, cohort, value) {
  if (!(value > 0)) return 0;
  if (rank <= 3) return 0.6;
  if (rank <= 10) return 0.35;
  if (rank <= 30) return 0.2;
  if (rank <= cohort * 0.01) return 0.1;
  return 0;
}

// ── shops ─────────────────────────────────────────────────────────────────

export const ownsShop = (p) => p.shop.ownTrades >= 20;
export const suppliesShops = (p) => p.shop.suppliedTrades >= 5 && p.shop.supplied >= 500;

/** A shop with a few dozen sales is not "the shops"; the model is told which it is. */
export function shopSize(p) {
  if (!ownsShop(p)) return null;
  if (ELITE.includes(tier(p.rank.shop, p.cohort, p.in.shop)) || p.shop.ownSales >= 250_000) return 'large';
  if (p.shop.ownTrades < 100 || p.shop.ownSales < 5_000) return 'small';
  return 'medium';
}

const SHOP_SIZE_PHRASE = {
  small: 'a small side shop with modest sales; do not make it sound like a big business',
  medium: 'a steady shop with regular sales',
  large: 'one of the busier shops on the server',
};

function shopRole(p) {
  if (ownsShop(p)) return suppliesShops(p) ? 'runs their own chest shops, and also sells items to other players\' shops' : 'runs their own chest shops';
  if (suppliesShops(p)) return 'does not run a shop; sells items to other players\' shops';
  if (p.shop.spendTrades > 0 || p.shop.suppliedTrades > 0) return 'does not run a shop; a customer of other players\' shops';
  return 'has not used chest shops';
}

// ── persona and scale ─────────────────────────────────────────────────────

const earnedOf = (p) => p.in.wages + p.in.shop + p.in.property + p.in.business + p.in.crime + p.in.jobs + p.in.transfers + p.in.api;

const NEW_ARRIVAL = { key: 'newcomer', title: 'New Arrival', crimeShare: 0 };
const MINIMALIST = { key: 'minimalist', title: 'The Minimalist', crimeShare: 0 };

/** A persona about money needs this much of that money behind it; below it the title would be a joke at the player's expense. */
const PERSONA_FLOOR = 1000;
/** The money each persona stands on. Firm, bank and transfer money needs ten times as much, for the reason it is scored at a quarter. */
const BEHIND = {
  shop: (p) => p.in.shop, jobs: (p) => p.in.jobs, wages: (p) => p.in.wages, crime: (p) => p.in.crime, property: (p) => p.in.property,
  finance: (p) => (p.in.business + p.in.api + p.in.transfers) / 10,
  spender: (p) => p.shop.spend,
};

/** Players with almost no history get a persona about arriving; everyone else is scored on where their money came from and went. */
export function persona(p) {
  if (p.thin) {
    if (p.newcomer) return NEW_ARRIVAL;
    // Seen over a couple of weeks at most: a short visit. Seen over months with a quiet ledger: someone who plays without touching money.
    return p.shortVisit ? { key: 'tourist', title: 'The Tourist', crimeShare: 0 } : MINIMALIST;
  }
  const earned = earnedOf(p);
  const share = (v) => (earned > 0 ? v / earned : 0);
  const trades = ownsShop(p) || p.shop.suppliedTrades >= 10;
  const scores = {
    shop: trades ? share(p.in.shop) + rankBonus(p.rank.shop, p.cohort, p.in.shop) : 0,
    jobs: share(p.in.jobs) + rankBonus(p.rank.jobs, p.cohort, p.in.jobs),
    wages: share(p.in.wages) + rankBonus(p.rank.wages, p.cohort, p.in.wages),
    // Firm, bank and transfer money is mostly deposits going round, so it counts a quarter.
    finance: 0.25 * share(p.in.business + p.in.api + p.in.transfers) + rankBonus(p.rank.business, p.cohort, p.in.business),
    crime: share(p.in.crime) + (share(p.in.crime) >= 0.3 ? 0.35 : 0),
    property: share(p.in.property),
    // Spending is scored below earning, so it only names a player who has no clear way of earning.
    spender: p.out.total > 0 ? 0.7 * (p.shop.spend / p.out.total) : 0,
  };
  const standing = Object.entries(scores).filter(([name, score]) => score > 0 && BEHIND[name](p) >= PERSONA_FLOOR).sort((a, b) => b[1] - a[1]);
  // Active on many days with little money to show for it: taxes, small change, moves between their own accounts.
  if (!standing.length) return p.newcomer ? NEW_ARRIVAL : MINIMALIST;
  let key = standing[0][0];
  let title = { jobs: 'The Grinder', wages: 'Model Employee', finance: 'The Financier', crime: 'Bounty Hunter', property: 'Property Baron' }[key];
  if (key === 'shop') {
    const owner = ownsShop(p) && p.shop.ownSales >= p.shop.supplied;
    key = owner ? 'shopOwner' : 'supplier';
    title = owner ? (ELITE.includes(tier(p.rank.shop, p.cohort, p.in.shop)) ? 'Market Mogul' : 'Shopkeeper') : 'The Supplier';
  }
  if (key === 'spender') title = p.shop.spend >= 50_000 ? 'Big Spender' : 'Loyal Customer';
  return { key, title, crimeShare: share(p.in.crime) };
}

/** How big their season was next to other players. Ranks tie heavily at the bottom, so the low end goes by days. */
export function scale(p) {
  if (p.days <= 1) return 'tiny';
  if (p.thin) return 'small';
  const best = Math.min(p.rank.txns, p.rank.days);
  if (best <= p.cohort * 0.01) return 'huge';
  if (best <= p.cohort * 0.05) return 'big';
  return 'moderate';
}

// ── what is true about them, in words ─────────────────────────────────────

const SOURCE_PHRASE = {
  wages: 'wages were their biggest source of money',
  shop: 'chest-shop trading was their biggest source of money',
  jobs: 'job payouts were their biggest source of money',
  crime: 'bounties were their biggest source of money',
  property: 'property was their biggest source of money',
  business: 'money paid by firms was their biggest source of money',
  transfers: 'payments from other players and firms were their biggest source of money',
};

/**
 * Comparisons the model would otherwise attempt between two figures it cannot
 * see. Worked out here and handed over as plain statements.
 */
function comparisons(p) {
  const out = [];
  const earned = earnedOf(p);
  if (earned >= 1000) {
    const [key, value] = Object.keys(SOURCE_PHRASE).map((k) => [k, p.in[k]]).sort((a, b) => b[1] - a[1])[0];
    if (value / earned >= 0.4) out.push(SOURCE_PHRASE[key]);
  }
  if (p.shop.spend >= 1000 && p.shop.spend > p.in.shop) out.push('spent more in chest shops than they made from them');
  if (p.fines && p.fines.total >= 400 && p.taxes >= 100) {
    out.push(p.fines.total > p.taxes ? 'paid more in fines than in tax' : 'paid more in tax than in fines');
  }
  return out;
}

/** The rankings worth telling: at most four, strongest first. */
export function rankings(p, season) {
  return [
    [p.days >= seasonDays(season) ? Infinity : p.rank.days, p.days, 'days with money moving on their account', 'active days'],
    [p.rank.shop, p.in.shop, 'money made from chest-shop trading', 'chest-shop income'],
    [p.rank.jobs, p.in.jobs, 'job payouts', 'job income'],
    [p.rank.wagesAmount, p.in.wages, 'wages', 'wages'],
    [p.rank.total, p.in.total, 'money flowing through their account', 'money in'],
    [p.rank.business, p.in.business, 'money received from firms', 'money from firms'],
    [p.rank.taxes, p.taxes, 'taxes paid', 'tax paid'],
    [p.rank.fines, p.fines?.total ?? 0, 'fines paid', 'fines paid'],
  ].map(([rank, value, what, label]) => ({ rank, what, label, tier: tier(rank, p.cohort, value) }))
    .filter((r) => ELITE.includes(r.tier))
    .sort((a, b) => ELITE.indexOf(a.tier) - ELITE.indexOf(b.tier) || a.rank - b.rank)
    .slice(0, 4);
}

function traits(p, who, season) {
  const out = [];
  const length = seasonDays(season);
  const joinedAt = daysBetween(season.from, p.firstSeen) / length;
  if (p.newcomer) out.push(!p.thin ? 'joined the server only recently and got busy straight away' : 'joined the server only recently');
  else if (joinedAt > 0.7) out.push('joined the server late in the season');
  else if (joinedAt > 0.3) out.push('joined the server around the middle of the season');
  const span = p.newcomer ? 'so far' : 'all season';
  if (p.days <= 1) out.push(p.txns <= 3 ? `money has moved on their account on a single day ${span}, and almost nothing has happened on it` : `money has moved on their account on a single day ${span}`);
  else if (p.thin) out.push(`money has moved on their account on only a handful of days ${span}`);
  if (who.key === 'tourist') out.push('came for one short visit');
  if (p.away) out.push('was away for the last part of the season and is only now back');
  if (p.days >= length) out.push('money moved on their account every single day of the season');
  if (p.streak >= 7) {
    const run = p.streak >= 100 ? 'months' : p.streak >= 30 ? 'weeks' : 'more than a week';
    out.push(p.streakLive
      ? `a run of consecutive active days lasting ${run} that is still going today`
      : `their longest run of consecutive active days lasted ${run}; it ended earlier in the season`);
  }
  // Top players are well ahead on almost everything, so only their strongest rankings are told.
  for (const r of rankings(p, season)) out.push(`${TIER_PHRASE[r.tier]} for ${r.what}`);
  if (p.paydays >= 50) out.push('holds down a job with regular paydays');
  if (!p.thin) out.push(...comparisons(p));
  return out;
}

// ── the figures a line may quote ──────────────────────────────────────────

/** What sort of value a placeholder stands for, read off the last words of its description. */
export function kindOf(desc) {
  if (/\(an amount\)$/.test(desc)) return 'amount';
  if (/\(a count[^)]*\)$/.test(desc)) return 'count';
  if (/\(a position\)$/.test(desc)) return 'rank';
  if (/\(day and month\)$/.test(desc)) return 'date';
  if (/\(a weekday name\)$/.test(desc)) return 'weekday';
  if (/item name/.test(desc)) return 'item';
  return 'name';
}

/** Kinds that are figures. A line may not set two of these against each other. */
export const FIGURE_KINDS = new Set(['amount', 'count', 'rank']);

/** Every placeholder this player's lines may use: the exact value, what it measures, and what kind of value it is. */
export function placeholders(p) {
  const ph = {};
  const add = (name, ok, value, desc) => { if (ok) ph[name] = { value, desc, kind: kindOf(desc) }; };
  const elite = (rank, value) => ELITE.includes(tier(rank, p.cohort, value));
  const item = 'a lower-case item name, already plural where needed';
  // A count is only offered from two upwards, so "{days_active} days" can never read "1 days".
  add('joined_on', p.joinedThisSeason, dayMonth(p.firstSeen), 'the date they first joined the server (day and month)');
  add('days_active', p.days >= 2, count(p.days), 'on how many days of the season money moved on their account (a count of days; say they were active on that many days)');
  add('streak_days', p.streak >= 7, count(p.streak), p.streakLive
    ? 'their current run of days in a row with money moving on their account, still going today (a count of days)'
    : 'their longest run of days in a row with money moving on their account; it ended earlier in the season (a count of days)');
  add('transactions', p.txns >= 10, count(p.txns), 'how many transactions touched their account over the whole season (a count)');
  add('money_in', p.in.total >= 1, money(p.in.total), p.thin
    ? 'all the money that came into their account, including the starting money every new player is given (an amount)'
    : 'all the money that came into their account over the whole season, from every source added together (an amount)');
  add('firm_income', p.in.business >= 1000, money(p.in.business), 'money that firms paid into their account over the whole season (an amount)');
  add('paydays', p.paydays >= 5, count(p.paydays), 'how many wage payouts they received over the whole season (a count)');
  add('wages', p.in.wages >= 100, money(p.in.wages), 'their total wages over the whole season (an amount)');
  add('shop_sales', ownsShop(p) && p.shop.ownSales >= 1000, money(p.shop.ownSales), 'money their own chest shops took in over the whole season (an amount)');
  add('shop_sale_count', ownsShop(p), count(p.shop.ownTrades), 'how many sales their own chest shops made over the whole season (a count)');
  add('item_sales', suppliesShops(p), money(p.shop.supplied), 'money they made by selling items to other players\' chest shops over the whole season (an amount)');
  add('shop_spend', p.shop.spend >= 500, money(p.shop.spend), 'money they spent buying from chest shops over the whole season (an amount)');
  add('best_seller', ownsShop(p) && Boolean(p.items.bestSeller), p.items.bestSeller && itemLabel(p.items.bestSeller.material), `the item that earned the most in their own chest shops (${item})`);
  add('top_item_supplied', (suppliesShops(p) || p.thin) && Boolean(p.items.supplied), p.items.supplied && itemLabel(p.items.supplied.material), `the item they made the most from when selling to other players' shops (${item})`);
  add('top_item_bought', Boolean(p.items.bought), p.items.bought && itemLabel(p.items.bought.material), `the item they spent the most on in chest shops (${item})`);
  add('job_income', p.in.jobs >= 500, money(p.in.jobs), 'money from job payouts over the whole season (an amount)');
  add('job_payouts', p.jobTxns >= 20, count(p.jobTxns), 'how many job payouts they received over the whole season (a count)');
  add('bounty_income', p.in.crime >= 500, money(p.in.crime), 'money they collected from bounties over the whole season (an amount)');
  add('taxes_paid', p.taxes >= 100, money(p.taxes), 'tax they paid over the whole season (an amount)');
  add('fines_paid', Boolean(p.fines) && p.fines.total >= 400, p.fines && money(p.fines.total), 'the total of the fines they were given (an amount)');
  add('fines_count', Boolean(p.fines) && p.fines.count >= 2, p.fines && count(p.fines.count), 'how many fines they were given (a count)');
  const busy = !p.thin && p.busiestTxns >= 20;
  add('busiest_day', busy, busy && dayMonth(p.busiestDay), 'the date of their busiest day (day and month)');
  add('busiest_day_transactions', busy, count(p.busiestTxns), 'how many transactions they had on that busiest day (a count)');
  const best = !p.thin && p.bestDayIncome >= 1000;
  add('best_day', best, best && dayMonth(p.bestDay), 'the date on which the most money came in (day and month)');
  add('best_day_income', best, money(p.bestDayIncome), 'how much came in on that best day (an amount)');
  add('favourite_weekday', p.days >= 14 && Boolean(p.weekday), p.weekday, 'the weekday they were busiest (a weekday name)');
  add('trading_partners', p.partners >= 5, count(p.partners), 'how many different players and firms they exchanged money with (a count)');
  add('top_payee', Boolean(p.payee), p.payee?.name, 'the name of whoever they paid the most');
  add('top_payer', Boolean(p.payer), p.payer?.name, 'the name of whoever paid them the most');
  add('shop_income_rank', elite(p.rank.shop, p.in.shop), `#${p.rank.shop}`, 'their position on the server for money made from chest-shop trading (a position)');
  add('job_income_rank', elite(p.rank.jobs, p.in.jobs), `#${p.rank.jobs}`, 'their position on the server for job income (a position)');
  add('wages_rank', elite(p.rank.wagesAmount, p.in.wages), `#${p.rank.wagesAmount}`, 'their position on the server for wages (a position)');
  add('fines_rank', elite(p.rank.fines, p.fines?.total ?? 0), `#${p.rank.fines}`, 'their position on the server for fines paid (a position)');
  return ph;
}

// ── the brief ─────────────────────────────────────────────────────────────

const ANGLES = ['dry wit', 'warm and proud', 'playful teasing', 'understated and deadpan'];
// Nobody is teased about a season in which they barely played.
const GENTLE_ANGLES = ['warm and welcoming', 'dry wit', 'understated and deadpan'];
const KIND = { BUSINESS: 'a firm', PERSONAL: 'another player' };

/** The same player always gets the same tone, so a second run does not change their brief. */
function angleFor(uuid, angles) {
  return angles[createHash('sha256').update(`wrapped-angle:${uuid}`).digest()[0] % angles.length];
}

/**
 * Everything about one player's story. `brief` is the whole of what a model is
 * told: no name, no id and no figure, only phrases and the names of the
 * placeholders it may use.
 */
export function buildStory(facts, season) {
  const p = derive(facts, season);
  const who = persona(p);
  const ph = placeholders(p);
  const size = scale(p);
  const angles = size === 'tiny' || size === 'small' ? GENTLE_ANGLES : ANGLES;
  const details = { shop_role: shopRole(p) };
  const shop = shopSize(p);
  if (shop) details.shop_size = SHOP_SIZE_PHRASE[shop];
  // How much of the total the top item accounts for, so the model knows whether "mostly" would be true.
  const part = (share) => (share >= 0.5 ? 'most' : share >= 0.25 ? 'a large part' : 'only a small part');
  if ('best_seller' in ph) details.best_selling_item_in_their_shops = `${ph.best_seller.value}, which made up ${part(p.items.bestSeller.share)} of their own shops' sales`;
  if ('top_item_supplied' in ph) details.item_they_sell_most_to_other_shops = `${ph.top_item_supplied.value}, which made up ${part(p.items.supplied.share)} of what they sold to other shops`;
  if ('top_item_bought' in ph) details.item_they_spend_most_on = `${ph.top_item_bought.value}, which made up ${part(p.items.bought.share)} of their shop spending`;
  if ('favourite_weekday' in ph) details.busiest_weekday = p.weekday;
  if (p.payee) details.top_payee_is = KIND[p.payee.kind];
  if (p.payer) details.top_payer_is = KIND[p.payer.kind];
  const brief = {
    persona: who.title,
    scale: size,
    angle: angleFor(p.uuid, angles),
    about_them: traits(p, who, season),
    details,
    placeholders: Object.fromEntries(Object.entries(ph).map(([name, v]) => [name, v.desc])),
  };
  return { p, who, ph, size, brief };
}
