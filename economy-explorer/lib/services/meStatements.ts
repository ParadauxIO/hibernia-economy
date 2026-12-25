import 'server-only';
import type { Viewer } from '@/lib/auth/viewer';
import { NotFoundError } from '@/lib/errors';
import { parseMoney, toDbString, type Cents } from '@/lib/money';
import { utcDay } from '@/lib/rollup/days';
import type { RangeCoverage } from '@/lib/services/rollup';
import { inConsistentSnapshot, selectAccountDayMark, selectAccountNetAfter, selectCurrentBalance } from '@/lib/sql/rollup';
import { selectFirstTxnIdsAtOrAfter, selectMonthlyFlowGroups, selectPostings, type MonthFlowGroupRow } from '@/lib/sql/me';
import type { MyAccount } from './meGroups';
import { addMonths, monthFirstDay, monthLastDay, monthOf, monthOrEmpty, summariseMonths, toFeedRow, type CategoryFlow, type FeedRow } from './meFlows';
import { coverageMap, coverageOf, personalAccounts, subjectOf } from './me';

// Monthly statements (spec §8.3), for one personal account or all of them
// together. Business and government accounts get statements on their own
// pages, never combined with personal ones.
//
// Opening and closing balances come from the rollups without a snapshot
// table: closing(month) = balance − every later day's net, and opening =
// closing − the month's net. The balance is the live one minus postings settled
// after the moment today's account_day rows were last read from the ledger (the
// mark, ACCOUNT_DAY_MARK_JOB), so it describes the same moment as the rollups
// and a newer posting cannot shift past months. The balance, the mark and the
// flows are read in one snapshot.
// Per statement: one rollup query, one txn-bound lookup and one query for the
// largest transactions. Relationships and coverage are the workspace's shared
// 30 s lookups; the mark is read fresh, since a stale one would subtract
// postings the rollups already hold.

const MONTH_RE = /^(\d{4})-(0[1-9]|1[0-2])$/;

export function parseMonth(value: string | undefined | null, now: Date = new Date()): string | null {
  if (!value || !MONTH_RE.test(value)) return null;
  const today = monthOf(utcDay(now));
  return value <= today && value >= '2020-01' ? value : null;
}

/** The canonical path of a statement page: the month only when it is a valid one. */
export function statementPath(raw: string, now: Date = new Date()): string {
  const month = parseMonth(raw, now);
  return month ? `/me/statements/${month}` : '/me/statements';
}

export interface StatementStep {
  key: string;
  label: string;
  /** Signed DECIMAL string. */
  value: string;
  direction: 'in' | 'out';
  internal: boolean;
}

export interface Statement {
  month: string;
  /** Null for all personal accounts together. */
  account: MyAccount | null;
  personal: MyAccount[];
  opening: string;
  closing: string;
  income: string;
  spending: string;
  taxPaid: string;
  taxByKind: Record<string, string>;
  /** Inflows by category, then outflows by category; internal moves last. */
  steps: StatementStep[];
  largest: FeedRow[];
  coverage: RangeCoverage;
  /** The month is still running: closing is "so far". */
  partial: boolean;
}

function stepsOf(categories: readonly CategoryFlow[]): StatementStep[] {
  const ins = categories.filter((c) => c.inflow > 0n && c.category !== 'internal')
    .map((c) => ({ key: `${c.key}:in`, label: c.label, value: toDbString(c.inflow), direction: 'in' as const, internal: false }));
  const outs = categories.filter((c) => c.outflow > 0n && c.category !== 'internal')
    .map((c) => ({ key: `${c.key}:out`, label: c.label, value: toDbString(-c.outflow), direction: 'out' as const, internal: false }));
  const internal = categories.find((c) => c.category === 'internal');
  const moves: StatementStep[] = [];
  if (internal && internal.inflow > 0n) moves.push({ key: 'internal:in', label: 'From your other accounts', value: toDbString(internal.inflow), direction: 'in', internal: true });
  if (internal && internal.outflow > 0n) moves.push({ key: 'internal:out', label: 'To your other accounts', value: toDbString(-internal.outflow), direction: 'out', internal: true });
  return [...ins, ...outs, ...moves];
}

const LARGEST_LIMIT = 10;

/**
 * The balance of `ids` as of the moment today's account_day rows were read, and
 * the monthly flows for `flowRange` (null: none), from one read-only snapshot
 * so a rollup commit cannot fall between the reads.
 *
 * Boundary: the mark has milliseconds but settlement_time whole seconds. A
 * posting stored at second S happened somewhere in [S, S + 1), so only seconds
 * after the mark's own second are certainly later. The mark is floored to its
 * second and postings with settlement_time strictly greater than that are
 * subtracted; the mark's own second counts as already read. A posting is
 * therefore never subtracted twice, and the rollup's own commit window is the
 * only slack left.
 */
async function readStatementFigures(ids: readonly number[], flowRange: { from: string; to: string } | null): Promise<{ current: Cents; flows: MonthFlowGroupRow[] }> {
  return inConsistentSnapshot(async (conn) => {
    const [live, mark] = await Promise.all([selectCurrentBalance(ids, conn), selectAccountDayMark(conn)]);
    const late = mark ? await selectAccountNetAfter(ids, new Date(Math.floor(mark.getTime() / 1000) * 1000), conn) : '0.00';
    const flows = flowRange ? await selectMonthlyFlowGroups(ids, flowRange.from, flowRange.to, conn) : [];
    return { current: parseMoney(live) - parseMoney(late), flows };
  });
}

export async function getStatement(viewer: Viewer, uuid: string, month: string, accountId: number | null, now: Date = new Date()): Promise<Statement> {
  const today = utcDay(now);
  const [map, mine] = await Promise.all([coverageMap(), personalAccounts(viewer, uuid)]);
  const personal = mine.accounts;
  const account = accountId === null ? null : personal.find((a) => a.id === accountId) ?? null;
  if (accountId !== null && !account) throw new NotFoundError();
  const subjects = account ? [account] : personal;
  const ids = subjects.map((a) => a.id);
  const first = monthFirstDay(month);
  const coverage = coverageOf(map, 'account_day', { from: first, to: today });

  const nextMonthStart = new Date(`${monthFirstDay(addMonths(month, 1))}T00:00:00Z`);
  const [{ current, flows }, bounds] = await Promise.all([
    readStatementFigures(ids, coverage.covered ? { from: first, to: today } : null),
    selectFirstTxnIdsAtOrAfter([new Date(`${first}T00:00:00Z`), nextMonthStart]),
  ]);
  const months = summariseMonths(flows);
  const m = monthOrEmpty(months, month);
  let later = 0n;
  for (const [key, value] of months) if (key > month) later += value.net;
  const closing = current - later;
  const opening = closing - m.net;

  const [fromTxn, toTxn] = bounds;
  const largest = fromTxn == null ? [] : await selectPostings({
    accounts: subjects.map(subjectOf), beforeTxnId: toTxn ?? null, fromTxnId: fromTxn, conditions: [],
    settled: { from: new Date(`${first}T00:00:00Z`), before: nextMonthStart },
    categories: null, counterpartyIds: null, texts: [], order: 'largest', limit: LARGEST_LIMIT,
  });

  return {
    month, account, personal,
    opening: toDbString(opening), closing: toDbString(closing),
    income: toDbString(m.income), spending: toDbString(m.spending), taxPaid: toDbString(m.taxPaid),
    taxByKind: Object.fromEntries(Object.entries(m.taxByKind).map(([k, v]) => [k, toDbString(v)])),
    steps: stepsOf(m.categories),
    largest: largest.map(toFeedRow),
    coverage,
    partial: monthLastDay(month) >= today,
  };
}

export interface StatementMonth {
  month: string;
  opening: string | null;
  closing: string | null;
  income: string | null;
  spending: string | null;
  covered: boolean;
}

/** The last 12 months with their opening, closing, income and spending (all personal accounts). One rollup query. */
export async function getStatementIndex(viewer: Viewer, uuid: string, now: Date = new Date()): Promise<{ months: StatementMonth[]; personal: MyAccount[]; coverage: RangeCoverage }> {
  const today = utcDay(now);
  const thisMonth = monthOf(today);
  const oldest = addMonths(thisMonth, -11);
  const [map, mine] = await Promise.all([coverageMap(), personalAccounts(viewer, uuid)]);
  const personal = mine.accounts;
  const coverage = coverageOf(map, 'account_day', { from: monthFirstDay(oldest), to: today });
  const from = coverage.covered ? monthFirstDay(oldest) : coverage.coveredFrom && coverage.coveredFrom > monthFirstDay(oldest) ? coverage.coveredFrom : monthFirstDay(oldest);
  const { current, flows } = await readStatementFigures(mine.ids, coverage.coveredTo ? { from, to: today } : null);
  const months = summariseMonths(flows);
  let closing = current;
  const out: StatementMonth[] = [];
  for (let i = 0; i < 12; i++) {
    const month = addMonths(thisMonth, -i);
    const covered = coverageOf(map, 'account_day', { from: monthFirstDay(month), to: today }).covered;
    const m = monthOrEmpty(months, month);
    const opening = closing - m.net;
    out.push({
      month,
      covered,
      opening: covered ? toDbString(opening) : null,
      closing: covered ? toDbString(closing) : null,
      income: covered ? toDbString(m.income) : null,
      spending: covered ? toDbString(m.spending) : null,
    });
    closing = opening;
  }
  return { months: out, personal, coverage };
}
