// The screens Treasury shows, built from one player's story. This is the whole
// contract between this script and the plugin (treasury_wrapped.recap, v1):
//
//   { "v": 1, "screens": [ { "title": "...", "lines": [ [ { "t": "text", "s": "hl" } ] ] } ] }
//
// A line is a list of segments. A segment is plain text `t` with an optional
// style `s`: hl (highlight), money, muted or strong. Treasury inserts every `t`
// as literal text and never parses it as markup, so a firm called "<red>Shop"
// shows as exactly that.
import { rankings } from './story.mjs';
import { clip, count, dayMonth, itemLabel, money } from './format.mjs';

export const RECAP_VERSION = 1;
/** The bounds Treasury enforces; a recap outside them is refused as "no recap". */
export const LIMITS = { screens: 12, lines: 14, segments: 12, text: 300, title: 60 };
export const STYLES = new Set(['hl', 'money', 'muted', 'strong']);

const t = (text) => ({ t: String(text) });
const hl = (text) => ({ t: String(text), s: 'hl' });
const cash = (amount) => ({ t: money(amount), s: 'money' });
const muted = (text) => ({ t: String(text), s: 'muted' });
const strong = (text) => ({ t: String(text), s: 'strong' });

const plural = (n, one, many = `${one}s`) => `${count(n)} ${Math.round(n) === 1 ? one : many}`;

const IN_LABELS = [
  ['wages', 'Wages'], ['shop', 'Chest shops'], ['jobs', 'Jobs'], ['crime', 'Bounties'], ['property', 'Property'],
  ['business', 'From firms'], ['transfers', 'Payments received'], ['api', 'Automated payments'],
];
const OUT_LABELS = [
  ['shop', 'Chest shops'], ['property', 'Property'], ['business', 'To firms'], ['transfers', 'Payments sent'],
  ['crime', 'Bounties'], ['api', 'Automated payments'], ['taxes', 'Taxes'], ['fines', 'Fines'],
];
const MAX_ROWS = 6;

/** The biggest sources or destinations, largest first, with whatever is left over as one last row. */
export function breakdown(amounts, labels, total) {
  const rows = labels.map(([key, label]) => ({ key, label, amount: amounts[key] ?? 0 }))
    .filter((row) => row.amount >= 1)
    .sort((a, b) => b.amount - a.amount)
    .slice(0, MAX_ROWS);
  const rest = total - rows.reduce((sum, row) => sum + row.amount, 0);
  if (rows.length && rest >= 1) rows.push({ key: 'rest', label: 'Everything else', amount: rest });
  return rows;
}

function opening(p, season) {
  const lines = [[t('Here is your season on the ledger, '), hl(p.name), t('.')]];
  if (p.thin && p.joinedThisSeason) lines.push([t('You joined on '), hl(dayMonth(p.firstSeen)), t('.')]);
  lines.push(p.days === 1
    ? [t('Money moved on your account on '), hl('a single day'), t('.')]
    : [t('Money moved on your account on '), hl(plural(p.days, 'day')), t(', in '), hl(plural(p.txns, 'transaction')), t('.')]);
  if (!p.thin) {
    if (p.streak >= 7) {
      lines.push(p.streakLive
        ? [t('You are on a run of '), hl(`${count(p.streak)} days`), t(' in a row, and it is still going.')]
        : [t('Your longest run was '), hl(`${count(p.streak)} days`), t(' in a row, ending on '), hl(dayMonth(p.streakEnd)), t('.')]);
    }
    if (p.busiestTxns >= 20) lines.push([t('Busiest day: '), hl(dayMonth(p.busiestDay)), t(', with '), hl(`${count(p.busiestTxns)} transactions`), t('.')]);
    if (p.days >= 14 && p.weekday) lines.push([t('You were busiest on '), hl(`${p.weekday}s`), t('.')]);
  } else {
    if (p.in.total >= 1) {
      lines.push(p.out.total >= 1
        ? [cash(p.in.total), t(' came in and '), cash(p.out.total), t(' went out.')]
        : [cash(p.in.total), t(' came in.')]);
    }
    if (p.in.wages >= 1) lines.push([t('Wages: '), cash(p.in.wages)]);
    lines.push(...shoppingLines(p));
  }
  lines.push([muted(`Covers ${dayMonth(season.from)} to ${dayMonth(season.until)}, your personal account only.`)]);
  return { title: `Your ${season.edition} Wrapped`, lines };
}

function moneyIn(p) {
  if (!(p.in.total >= 1)) return null;
  const lines = [[cash(p.in.total), t(' came into your account.')]];
  for (const row of breakdown(p.in, IN_LABELS, p.in.total)) {
    const line = [t(`${row.label}: `), cash(row.amount)];
    if (row.key === 'wages' && p.paydays >= 2) line.push(muted(` (${count(p.paydays)} paydays)`));
    lines.push(line);
  }
  if (p.bestDayIncome >= 1000) lines.push([t('Best day: '), hl(dayMonth(p.bestDay)), t(', when '), cash(p.bestDayIncome), t(' came in.')]);
  return { title: 'Money in', lines };
}

function moneyOut(p) {
  if (!(p.out.total >= 1)) return null;
  // Taxes are shown net of refunds, and fines as the government recorded them, so both match the closing lines.
  const amounts = { ...p.out, taxes: Math.max(0, p.taxes), fines: p.fines?.total ?? 0 };
  const lines = [[cash(p.out.total), t(' went out.')]];
  for (const row of breakdown(amounts, OUT_LABELS, p.out.total)) {
    const line = [t(`${row.label}: `), cash(row.amount)];
    if (row.key === 'fines' && p.fines) line.push(muted(` (${plural(p.fines.count, 'fine')})`));
    lines.push(line);
  }
  return { title: 'Money out', lines };
}

function shoppingLines(p) {
  const lines = [];
  if (p.shop.spendTrades >= 1) {
    lines.push([t('You bought from shops '), hl(plural(p.shop.spendTrades, 'time')), t(', spending '), cash(p.shop.spend), t('.')]);
    if (p.items.bought) lines.push([t('Biggest buy: '), hl(itemLabel(p.items.bought.material)), t('.')]);
  }
  return lines;
}

function shops(p) {
  const lines = [];
  if (p.shop.ownTrades >= 1) {
    lines.push([t('Your own shops made '), hl(plural(p.shop.ownTrades, 'sale')), t(', taking in '), cash(p.shop.ownSales), t('.')]);
    if (p.items.bestSeller) lines.push([t('Best seller: '), hl(itemLabel(p.items.bestSeller.material)), t('.')]);
  }
  if (p.shop.suppliedTrades >= 1) {
    lines.push([t('You sold to other players\' shops '), hl(plural(p.shop.suppliedTrades, 'time')), t(', making '), cash(p.shop.supplied), t('.')]);
    if (p.items.supplied) lines.push([t('Top earner: '), hl(itemLabel(p.items.supplied.material)), t('.')]);
  }
  lines.push(...shoppingLines(p));
  return lines.length ? { title: 'Shops', lines } : null;
}

function people(p) {
  const lines = [];
  if (p.partners >= 2) lines.push([t('You exchanged money with '), hl(`${count(p.partners)} different players and firms`), t('.')]);
  if (p.payee) lines.push([t('You paid the most to '), hl(clip(p.payee.name, 60)), t('.')]);
  if (p.payer) lines.push([hl(clip(p.payer.name, 60)), t(' paid you the most.')]);
  return lines.length ? { title: 'People', lines } : null;
}

function finale(story, shown, season, options) {
  const { p, who } = story;
  const lines = [[muted(`Your ${season.edition} persona`)], [strong(shown.tagline)], [t(shown.highlight)]];
  const ranked = p.thin ? [] : rankings(p, season).filter((r) => Number.isFinite(r.rank)).slice(0, 3);
  for (const r of ranked) lines.push([hl(`#${count(r.rank)}`), t(` on the server for ${r.label}`)]);
  lines.push([t(shown.signoff)]);
  // The count is of players who have a recap, which is who the standings are among.
  if (ranked.length) lines.push([muted(`Out of ${count(p.cohort)} players with a ${season.edition} Wrapped.`)]);
  if (options.aiNote && options.fromModel > 0) lines.push([muted('Closing lines written by AI from your totals.')]);
  return { title: who.title, lines };
}

/**
 * @param story    from buildStory
 * @param shown    the three closing lines, already filled in
 * @param options  { aiNote, fromModel }: say so on the last screen when a model wrote any of the lines
 */
export function buildRecap(story, shown, season, options = {}) {
  const { p } = story;
  const screens = p.thin
    ? [opening(p, season), finale(story, shown, season, options)]
    : [opening(p, season), moneyIn(p), moneyOut(p), shops(p), people(p), finale(story, shown, season, options)].filter(Boolean);
  const recap = { v: RECAP_VERSION, screens };
  const problem = recapProblem(recap);
  if (problem) throw new Error(`recap for ${p.uuid} breaks the contract: ${problem}`);
  return recap;
}

/** Why a recap would be refused by Treasury, or null when it is within the contract. */
export function recapProblem(recap) {
  if (recap?.v !== RECAP_VERSION) return 'wrong version';
  if (!Array.isArray(recap.screens) || recap.screens.length < 1 || recap.screens.length > LIMITS.screens) return 'screen count';
  for (const screen of recap.screens) {
    if (typeof screen.title !== 'string' || !screen.title.trim() || screen.title.length > LIMITS.title) return 'title';
    if (!Array.isArray(screen.lines) || screen.lines.length < 1 || screen.lines.length > LIMITS.lines) return `line count on "${screen.title}"`;
    for (const line of screen.lines) {
      if (!Array.isArray(line) || line.length < 1 || line.length > LIMITS.segments) return `segment count on "${screen.title}"`;
      for (const segment of line) {
        if (typeof segment.t !== 'string' || !segment.t || segment.t.length > LIMITS.text) return `segment text on "${screen.title}"`;
        if (segment.s !== undefined && !STYLES.has(segment.s)) return `style on "${screen.title}"`;
      }
    }
  }
  return null;
}

/** A recap as plain text, for reading in a terminal. */
export function recapToText(recap) {
  return recap.screens.map((screen, i) => [
    `── ${i + 1}/${recap.screens.length}  ${screen.title}`,
    ...screen.lines.map((line) => `   ${line.map((segment) => segment.t).join('')}`),
  ].join('\n')).join('\n');
}
