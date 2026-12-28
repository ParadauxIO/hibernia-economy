// The screens /firm wrapped shows, built from one firm's story. The format is
// the one documented at the top of recap.mjs (v1, the same limits and styles as
// the player recap), so the plugin reads both with one parser. Written to the
// firm: "your firm", to whoever works there and opens it.
import { firmRankings } from './firm-story.mjs';
import { clip, count, dayMonth, itemLabel, money } from './format.mjs';
import { RECAP_VERSION, breakdown, recapProblem } from './recap.mjs';

const t = (text) => ({ t: String(text) });
const hl = (text) => ({ t: String(text), s: 'hl' });
const cash = (amount) => ({ t: money(amount), s: 'money' });
const muted = (text) => ({ t: String(text), s: 'muted' });
const strong = (text) => ({ t: String(text), s: 'strong' });

const plural = (n, one, many = `${one}s`) => `${count(n)} ${Math.round(n) === 1 ? one : many}`;

const IN_LABELS = [
  ['shop', 'Chest shops'], ['players', 'Deposits and payments from players'], ['firms', 'Payments from other firms'],
  ['api', 'Automated payments'], ['government', 'Government payments'], ['property', 'Property'], ['wages', 'Wages'],
];
const OUT_LABELS = [
  ['shop', 'Chest shops'], ['players', 'Withdrawals and payments to players'], ['firms', 'Payments to other firms'],
  ['api', 'Automated payments'], ['property', 'Property'], ['wages', 'Wages'], ['taxes', 'Taxes'], ['fines', 'Fines'],
];

function opening(p, season) {
  const lines = [[t('Here is your firm\'s season on the ledger, '), hl(clip(p.name, 60)), t('.')]];
  if (p.thin && p.foundedThisSeason) lines.push([t('Your firm was set up on '), hl(dayMonth(p.createdAt)), t('.')]);
  lines.push(p.days === 1
    ? [t('Money moved on your firm\'s accounts on '), hl('a single day'), t('.')]
    : [t('Money moved on your firm\'s accounts on '), hl(plural(p.days, 'day')), t(', in '), hl(plural(p.txns, 'transaction')), t('.')]);
  if (!p.thin) {
    if (p.streak >= 7) {
      lines.push(p.streakLive
        ? [t('Your firm is on a run of '), hl(`${count(p.streak)} days`), t(' in a row, and it is still going.')]
        : [t('Its longest run was '), hl(`${count(p.streak)} days`), t(' in a row, ending on '), hl(dayMonth(p.streakEnd)), t('.')]);
    }
    if (p.busiestTxns >= 20) lines.push([t('Busiest day: '), hl(dayMonth(p.busiestDay)), t(', with '), hl(`${count(p.busiestTxns)} transactions`), t('.')]);
    if (p.days >= 14 && p.weekday) lines.push([t('Your firm was busiest on '), hl(`${p.weekday}s`), t('.')]);
  } else {
    if (p.in.total >= 1) {
      lines.push(p.out.total >= 1
        ? [cash(p.in.total), t(' came in and '), cash(p.out.total), t(' went out.')]
        : [cash(p.in.total), t(' came in.')]);
    }
    if (p.shop.ownTrades >= 1) lines.push([t('Its shops made '), hl(plural(p.shop.ownTrades, 'sale')), t(', taking in '), cash(p.shop.ownSales), t('.')]);
  }
  lines.push([muted(`Covers ${dayMonth(season.from)} to ${dayMonth(season.until)}, your firm's own accounts only.`)]);
  return { title: `Your firm's ${season.edition} Wrapped`, lines };
}

function moneyIn(p) {
  if (!(p.in.total >= 1)) return null;
  const lines = [[cash(p.in.total), t(' came into your firm\'s accounts.')]];
  for (const row of breakdown(p.in, IN_LABELS, p.in.total)) lines.push([t(`${row.label}: `), cash(row.amount)]);
  // Deposits by the people who work there are not sales, and the total must not read as if they were.
  // Point at the Shops screen only when the recap has one.
  const hasShops = p.shop.ownTrades >= 1 || p.shop.restockTrades >= 1;
  if (p.in.players >= 1) lines.push([muted(hasShops ? 'Deposits by your team are not sales. Shop sales are on the Shops screen.' : 'Deposits by your team are not sales.')]);
  return { title: 'Money in', lines };
}

function moneyOut(p) {
  if (!(p.out.total >= 1)) return null;
  const amounts = { ...p.out, taxes: Math.max(0, p.taxes) };
  const lines = [[cash(p.out.total), t(' went out.')]];
  for (const row of breakdown(amounts, OUT_LABELS, p.out.total)) lines.push([t(`${row.label}: `), cash(row.amount)]);
  return { title: 'Money out', lines };
}

function shops(p) {
  const lines = [];
  if (p.shop.ownTrades >= 1) {
    lines.push([t('Your firm\'s shops made '), hl(plural(p.shop.ownTrades, 'sale')), t(', taking in '), cash(p.shop.ownSales), t('.')]);
    if (p.shop.customers >= 2) lines.push([hl(`${count(p.shop.customers)} different players`), t(' shopped there.')]);
    if (p.items.bestSeller) lines.push([t('Best seller: '), hl(itemLabel(p.items.bestSeller.material)), t('.')]);
  }
  if (p.shop.restockTrades >= 1) {
    lines.push([t('Its shops paid players '), cash(p.shop.restock), t(' for stock, over '), hl(plural(p.shop.restockTrades, 'sale')), t('.')]);
  }
  return lines.length ? { title: 'Shops', lines } : null;
}

function people(p) {
  const lines = [];
  if (p.partners >= 2) lines.push([t('Your firm exchanged money with '), hl(`${count(p.partners)} different players and firms`), t('.')]);
  if (p.payer) lines.push([hl(clip(p.payer.name, 60)), t(' paid your firm the most.')]);
  if (p.payee) lines.push([t('Your firm paid the most to '), hl(clip(p.payee.name, 60)), t('.')]);
  if (lines.length) lines.push([muted('Your own team is not counted.')]);
  return lines.length > 1 ? { title: 'Customers and partners', lines } : null;
}

function team(p) {
  const lines = [];
  if (p.team.employees >= 1) lines.push([t('Your firm has '), hl(plural(p.team.employees, 'employee')), t(' at the moment.')]);
  if (p.team.joined >= 1) lines.push([hl(`${count(p.team.joined)} of them`), t(' joined this season.')]);
  if (p.staff.paid >= 100) lines.push([cash(p.staff.paid), t(' was paid into employees\' own accounts.')]);
  return lines.length ? { title: 'Your team', lines } : null;
}

function finale(story, shown, season, options) {
  const { p, who } = story;
  const lines = [[muted(`Your firm's ${season.edition} persona`)], [strong(shown.tagline)], [t(shown.highlight)]];
  const ranked = p.thin ? [] : firmRankings(p, season).filter((r) => Number.isFinite(r.rank)).slice(0, 3);
  for (const r of ranked) lines.push([hl(`#${count(r.rank)}`), t(` among firms for ${r.label}`)]);
  lines.push([t(shown.signoff)]);
  if (ranked.length) lines.push([muted(`Out of ${count(p.cohort)} firms with a ${season.edition} Wrapped.`)]);
  if (options.aiNote && options.fromModel > 0) lines.push([muted('Closing lines written by AI from your firm\'s totals.')]);
  return { title: who.title, lines };
}

/**
 * @param story    from buildFirmStory
 * @param shown    the three closing lines, already filled in
 * @param options  { aiNote, fromModel }: say so on the last screen when a model wrote any of the lines
 */
export function buildFirmRecap(story, shown, season, options = {}) {
  const { p } = story;
  const screens = p.thin
    ? [opening(p, season), finale(story, shown, season, options)]
    : [opening(p, season), moneyIn(p), moneyOut(p), shops(p), people(p), team(p), finale(story, shown, season, options)].filter(Boolean);
  const recap = { v: RECAP_VERSION, screens };
  const problem = recapProblem(recap);
  if (problem) throw new Error(`recap for firm ${p.firmId} breaks the contract: ${problem}`);
  return recap;
}
