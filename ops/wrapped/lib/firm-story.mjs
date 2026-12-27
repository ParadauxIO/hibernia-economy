// From one firm's figures to what its recap says: a persona, how big the
// season was, the figures that may be quoted, and the brief a language model is
// given. The voice is "your firm", spoken to whoever works there and opens the
// recap. Pure functions, like story.mjs.
import { createHash } from 'node:crypto';
import { count, dayMonth, daysBetween, itemLabel, money } from './format.mjs';
import { ELITE, kindOf, seasonDays, tier } from './story.mjs';

const TIER_PHRASE = {
  podium: 'on the podium among all firms',
  'top-ten': 'among the very best firms on the whole server',
  'top-one-percent': 'far ahead of almost every other firm',
};

/** A firm with fewer sales than this does not "run shops" in any sense worth a line. */
export const hasShop = (p) => p.shop.ownTrades >= 20;
/** A persona about money needs this much of that money behind it. */
const PERSONA_FLOOR = 1000;
/** Share of all the money moved that is bank or bot traffic, from which a firm is told as a clearing house. */
const PASS_THROUGH_SHARE = 0.5;
const PASS_THROUGH_FLOOR = 10_000;
const PAYROLL_SHARE = 0.25;
const CONNECTED_PARTNERS = 25;

export function deriveFirm(facts, season) {
  const gross = facts.in.total + facts.out.total;
  return {
    ...facts,
    thin: facts.days < season.fullStoryDays,
    streakLive: facts.streak > 0 && daysBetween(facts.streakEnd, season.until) <= 1,
    foundedThisSeason: daysBetween(season.from, facts.createdAt) >= 3,
    newVenture: daysBetween(facts.createdAt, season.until) <= 30,
    ownsShop: hasShop(facts),
    passThrough: gross >= PASS_THROUGH_FLOOR && (facts.in.api + facts.out.api) / gross >= PASS_THROUGH_SHARE,
  };
}

export const shopSizeOf = (p) => {
  if (!p.ownsShop) return null;
  if (ELITE.includes(tier(p.rank.shop, p.cohort, p.shop.ownSales)) || p.shop.ownSales >= 250_000) return 'large';
  if (p.shop.ownTrades < 100 || p.shop.ownSales < 5_000) return 'small';
  return 'medium';
};
const SHOP_SIZE_PHRASE = {
  small: 'a small shop with modest sales; do not make it sound like a big business',
  medium: 'a steady shop with regular sales',
  large: 'one of the busier shops on the server',
};

const PERSONAS = {
  clearing: { key: 'clearing', title: 'The Clearing House' },
  marketLeader: { key: 'marketLeader', title: 'Market Leader' },
  merchant: { key: 'merchant', title: 'Main Street Merchant' },
  payroll: { key: 'payroll', title: 'Pay Day Provider' },
  connected: { key: 'connected', title: 'Well Connected' },
  steady: { key: 'steady', title: 'Steady Operator' },
  newVenture: { key: 'newVenture', title: 'New Venture' },
  quiet: { key: 'quiet', title: 'Quiet Operator' },
};

/**
 * The title on the last screen, in this order of precedence. A firm whose money
 * mostly came through the REST API is a bank or a bot's account, and is never
 * told as having earned it.
 */
export function firmPersona(p) {
  if (p.thin) return p.newVenture ? PERSONAS.newVenture : PERSONAS.quiet;
  if (p.passThrough) return PERSONAS.clearing;
  if (p.ownsShop && p.shop.ownSales >= PERSONA_FLOOR) {
    return ELITE.includes(tier(p.rank.shop, p.cohort, p.shop.ownSales)) ? PERSONAS.marketLeader : PERSONAS.merchant;
  }
  if (p.staff.paid >= PERSONA_FLOOR && p.staff.paid >= PAYROLL_SHARE * p.out.total) return PERSONAS.payroll;
  if (p.partners >= CONNECTED_PARTNERS) return PERSONAS.connected;
  return PERSONAS.steady;
}

/** How big the season was next to other firms. */
export function firmScale(p) {
  if (p.days <= 1) return 'tiny';
  if (p.thin) return 'small';
  const best = Math.min(p.rank.txns, p.rank.days);
  if (best <= p.cohort * 0.01) return 'huge';
  if (best <= p.cohort * 0.05) return 'big';
  return 'moderate';
}

/** The rankings worth telling: at most four, strongest first. */
export function firmRankings(p, season) {
  return [
    [p.days >= seasonDays(season) ? Infinity : p.rank.days, p.days, 'days with money moving', 'active days'],
    [p.rank.shop, p.shop.ownSales, 'chest-shop sales', 'chest-shop sales'],
    [p.rank.customers, p.shop.customers, 'different shop customers', 'shop customers'],
    [p.rank.staff, p.staff.paid, 'money paid into employees\' accounts', 'payments to employees'],
  ].map(([rank, value, what, label]) => ({ rank, what, label, tier: tier(rank, p.cohort, value) }))
    .filter((r) => ELITE.includes(r.tier))
    .sort((a, b) => ELITE.indexOf(a.tier) - ELITE.indexOf(b.tier) || a.rank - b.rank)
    .slice(0, 4);
}

function traits(p, who, season) {
  const out = [];
  const length = seasonDays(season);
  if (p.newVenture) out.push(!p.thin ? 'the firm was set up only recently and got busy straight away' : 'the firm was set up only recently');
  else if (p.foundedThisSeason) out.push('the firm was set up during the season');
  if (p.days <= 1) out.push('money has moved on the firm\'s accounts on a single day');
  else if (p.thin) out.push('money has moved on the firm\'s accounts on only a handful of days');
  if (p.days >= length) out.push('money moved on the firm\'s accounts every single day of the season');
  if (p.streak >= 7) {
    const run = p.streak >= 100 ? 'months' : p.streak >= 30 ? 'weeks' : 'more than a week';
    out.push(p.streakLive
      ? `a run of consecutive active days lasting ${run} that is still going today`
      : `the longest run of consecutive active days lasted ${run}; it ended earlier in the season`);
  }
  for (const r of firmRankings(p, season)) out.push(`${TIER_PHRASE[r.tier]} for ${r.what}`);
  if (p.passThrough) {
    out.push('most of the money that moved through its accounts was automated payments that passed through; say it passed through or was handled, never that the firm earned, made or took in that money, and never call it a bank or deposits');
  } else if (!p.thin && p.in.total >= 1000 && p.in.players / p.in.total >= 0.5) {
    out.push('most of the money that came into its accounts was deposits and payments from players, not sales; never call it revenue, earnings or takings');
  }
  if (p.team.employees >= 2) out.push('a firm with a team of employees');
  return out;
}

/** Every placeholder this firm's lines may use: the exact value, what it measures, and what kind of value it is. */
export function firmPlaceholders(p) {
  const ph = {};
  const add = (name, ok, value, desc) => { if (ok) ph[name] = { value, desc, kind: kindOf(desc) }; };
  const elite = (rank, value) => ELITE.includes(tier(rank, p.cohort, value));
  const item = 'a lower-case item name, already plural where needed';
  add('founded_on', p.foundedThisSeason, dayMonth(p.createdAt), 'the date the firm was set up (day and month)');
  add('days_active', p.days >= 2, count(p.days), 'on how many days of the season money moved on the firm\'s accounts (a count of days; say the firm was active on that many days)');
  add('streak_days', p.streak >= 7, count(p.streak), p.streakLive
    ? 'the firm\'s current run of days in a row with money moving on its accounts, still going today (a count of days)'
    : 'the firm\'s longest run of days in a row with money moving on its accounts; it ended earlier in the season (a count of days)');
  add('transactions', p.txns >= 10, count(p.txns), 'how many transactions touched the firm\'s accounts over the whole season (a count)');
  add('money_in', !p.passThrough && p.in.total >= 1, money(p.in.total), 'all the money that came into the firm\'s accounts over the whole season: deposits and payments from players, shop money and everything else added together; it is not sales or revenue (an amount)');
  add('shop_sales', p.ownsShop && p.shop.ownSales >= 1000, money(p.shop.ownSales), 'money the firm\'s own chest shops took in over the whole season (an amount)');
  add('shop_sale_count', p.ownsShop, count(p.shop.ownTrades), 'how many sales the firm\'s own chest shops made over the whole season (a count)');
  add('shop_customers', p.ownsShop && p.shop.customers >= 2, count(p.shop.customers), 'how many different players bought from the firm\'s chest shops over the whole season (a count)');
  add('best_seller', p.ownsShop && Boolean(p.items.bestSeller), p.items.bestSeller && itemLabel(p.items.bestSeller.material), `the item that earned the most in the firm's chest shops (${item})`);
  add('restock_spend', p.shop.restock >= 1000, money(p.shop.restock), 'money the firm\'s shops paid players for stock over the whole season (an amount)');
  add('taxes_paid', p.taxes >= 100, money(p.taxes), 'tax the firm paid over the whole season (an amount)');
  const busy = !p.thin && p.busiestTxns >= 20;
  add('busiest_day', busy, busy && dayMonth(p.busiestDay), 'the date of the firm\'s busiest day (day and month)');
  add('busiest_day_transactions', busy, count(p.busiestTxns), 'how many transactions the firm had on that busiest day (a count)');
  add('favourite_weekday', p.days >= 14 && Boolean(p.weekday), p.weekday, 'the weekday the firm was busiest (a weekday name)');
  add('trading_partners', p.partners >= 5, count(p.partners), 'how many different players and firms the firm exchanged money with, not counting its own team (a count)');
  add('top_customer', Boolean(p.payer), p.payer?.name, 'the name of whoever paid the firm the most');
  add('top_supplier', Boolean(p.payee), p.payee?.name, 'the name of whoever the firm paid the most');
  add('employees', p.team.employees >= 2, count(p.team.employees), 'how many people work at the firm at the moment (a count)');
  add('new_hires', p.team.joined >= 2, count(p.team.joined), 'how many people joined the firm\'s team during the season (a count)');
  add('staff_paid', p.staff.paid >= 1000, money(p.staff.paid), 'money the firm paid into its employees\' own accounts over the whole season (an amount)');
  add('shop_sales_rank', elite(p.rank.shop, p.shop.ownSales), `#${p.rank.shop}`, 'the firm\'s position among all firms for chest-shop sales (a position)');
  add('customers_rank', elite(p.rank.customers, p.shop.customers), `#${p.rank.customers}`, 'the firm\'s position among all firms for number of shop customers (a position)');
  add('payroll_rank', elite(p.rank.staff, p.staff.paid), `#${p.rank.staff}`, 'the firm\'s position among all firms for money paid to employees (a position)');
  return ph;
}

const ANGLES = ['dry wit', 'warm and proud', 'playful teasing', 'understated and deadpan'];
const GENTLE_ANGLES = ['warm and welcoming', 'dry wit', 'understated and deadpan'];
const KIND = { BUSINESS: 'another firm', PERSONAL: 'a player' };

const angleFor = (firmId, angles) => angles[createHash('sha256').update(`wrapped-firm-angle:${firmId}`).digest()[0] % angles.length];

/**
 * Everything about one firm's story. `brief` is the whole of what a model is
 * told: no name, no id and no figure, only phrases and the names of the
 * placeholders it may use. `firm: true` marks the story for the caption checks.
 */
export function buildFirmStory(facts, season) {
  const p = deriveFirm(facts, season);
  const who = firmPersona(p);
  const ph = firmPlaceholders(p);
  const size = firmScale(p);
  const details = { shop_role: p.ownsShop ? 'the firm runs its own chest shops' : 'the firm has no chest shops; never mention shops, stock or shelves' };
  const shop = shopSizeOf(p);
  if (shop) details.shop_size = SHOP_SIZE_PHRASE[shop];
  const part = (share) => (share >= 0.5 ? 'most' : share >= 0.25 ? 'a large part' : 'only a small part');
  if ('best_seller' in ph) details.best_selling_item = `${ph.best_seller.value}, which made up ${part(p.items.bestSeller.share)} of the shops' sales`;
  if ('favourite_weekday' in ph) details.busiest_weekday = p.weekday;
  if (p.payee) details.top_supplier_is = KIND[p.payee.kind];
  if (p.payer) details.top_customer_is = KIND[p.payer.kind];
  const angles = size === 'tiny' || size === 'small' ? GENTLE_ANGLES : ANGLES;
  const brief = {
    persona: who.title,
    scale: size,
    angle: angleFor(p.firmId, angles),
    about_the_firm: traits(p, who, season),
    details,
    placeholders: Object.fromEntries(Object.entries(ph).map(([name, v]) => [name, v.desc])),
  };
  return { firm: true, p, who, ph, size, brief };
}
