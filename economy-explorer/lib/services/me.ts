import 'server-only';
import { deriveBalances } from '@/lib/balances';
export { deriveBalances } from '@/lib/balances';
import { memo } from '@/lib/cache';
import { hasPermission } from '@/lib/auth/policy';
import type { Viewer } from '@/lib/auth/viewer';
import { parseMoney, toDbString } from '@/lib/money';
import { addDays, utcDay, type DayRange } from '@/lib/rollup/days';
import type { RollupJob } from '@/lib/rollup/steps';
import { balanceAtRollupMark, coveredPart, rangeCoverage, rollupCoverage, type CoverageMap, type RangeCoverage } from '@/lib/services/rollup';
import {
  selectAccountRelations, selectFirmRoles, selectMonthlyFlowGroups, selectPostings, selectTopCounterparties,
  type AccountRelationRow, type FirmRoleRow, type SubjectAccount, type TopCounterpartyRow,
} from '@/lib/sql/me';
import { govUnitsForAccounts } from '@/lib/sql/govUnits';
import { inConsistentSnapshot, selectAccountNetSince } from '@/lib/sql/rollup';
import { groupAccounts, personalOf, toAccounts, type AccountGroup, type MyAccount } from './meGroups';
import {
  addMonths, changeFraction, monthFirstDay, monthOf, monthOrEmpty, summariseMonths, toFeedRow, type FeedRow, type MonthFlows,
} from './meFlows';

// The player's own workspace (spec §8). Pages call these; they call lib/sql.
//
// Access: every function takes the resolved Viewer and the player whose data
// is shown. Readable accounts are the player's relationships (ownership plus
// account_read_access_web, spelled out per kind in selectAccountRelations),
// gated by RBAC exactly like readableAccountIds: `account.read.all`, or
// `account.read` with a linked identity.

/** Per-viewer cache window for /me (spec §8.8). */
export const ME_CACHE_MS = 30_000;
const ME_MAX_STALE_MS = 60_000;

export type MeGate = { ok: true; uuid: string; name: string | null } | { ok: false; kind: 'private' | 'login' | 'link' | 'unavailable' };

/**
 * The /me gates in order: missing permission, then anonymous, then unlinked.
 * Every /me page calls this itself; the layout's sidebar is presentation only.
 */
export function meGate(viewer: Viewer, permission: 'player.read' | 'webhooks.read' = 'player.read'): MeGate {
  if (!viewer.anon && viewer.identityUnavailable) return { ok: false, kind: 'unavailable' };
  if (!viewer.anon && !hasPermission(viewer, permission)) return { ok: false, kind: 'private' };
  if (viewer.anon) return { ok: false, kind: 'login' };
  if (!viewer.linked || !viewer.minecraftUuid) return { ok: false, kind: 'link' };
  return { ok: true, uuid: viewer.minecraftUuid, name: viewer.minecraftName };
}

/** RBAC half of account reads: may this viewer read accounts through relationships at all? */
function canReadAccounts(viewer: Viewer): boolean {
  return hasPermission(viewer, 'account.read.all') || (hasPermission(viewer, 'account.read') && !!viewer.minecraftUuid);
}

/** The cache key suffix: who is looking, when it isn't the player themselves (the admin player view). */
function viewerSuffix(viewer: Viewer, uuid: string): string {
  return viewer.minecraftUuid === uuid ? '' : `:as:${viewer.minecraftUuid ?? 'none'}`;
}

/** Relationship rows for the player, cached per player for the /me window. One query. */
export function relationsFor(uuid: string): Promise<AccountRelationRow[]> {
  return memo(`me-accounts:${uuid}`, ME_CACHE_MS, () => selectAccountRelations(uuid), { maxStaleMs: ME_MAX_STALE_MS });
}

/** Firm roles for the player, cached like relations. One query. */
export function firmRolesFor(uuid: string): Promise<FirmRoleRow[]> {
  return memo(`me-firm-roles:${uuid}`, ME_CACHE_MS, () => selectFirmRoles(uuid), { maxStaleMs: ME_MAX_STALE_MS });
}

/** Everything the player can read (`all`) and, separately, their personal accounts with ids and total balance. */
export async function personalAccounts(viewer: Viewer, uuid: string): Promise<ReturnType<typeof personalOf> & { all: MyAccount[] }> {
  const all = await myAccounts(viewer, uuid);
  return { all, ...personalOf(all, uuid) };
}

/** Accounts the viewer may read on the player's behalf, with every relationship kind. */
export async function myAccounts(viewer: Viewer, uuid: string): Promise<MyAccount[]> {
  if (!canReadAccounts(viewer)) return [];
  return toAccounts(await relationsFor(uuid));
}

export function subjectOf(a: MyAccount): SubjectAccount {
  return { accountId: a.id, accountType: a.type, ownerUuid: a.ownerUuid, firmId: a.firmId };
}

// ── Rollup coverage ───────────────────────────────────────────────────────
//
// lib/services/rollup's helpers each read the coverage table; /me reads it once
// per window and applies the shared coverage rule to it, so a page stays inside its budget.

/** Every rollup job's coverage, shared by all /me pages for the cache window. One small-table query. */
export function coverageMap(): Promise<CoverageMap> {
  return memo('me-rollup-coverage', ME_CACHE_MS, rollupCoverage, { maxStaleMs: ME_MAX_STALE_MS });
}

/** Coverage of `range` for one job, from the map read once for the page. */
export function coverageOf(map: CoverageMap, job: RollupJob, range: DayRange): RangeCoverage {
  return rangeCoverage(job, map[job], range);
}

export { coveredPart };

// ── Overview ──────────────────────────────────────────────────────────────

export interface CounterpartyTotal {
  accountId: number;
  accountType: string;
  name: string;
  firmId: number | null;
  firmName: string | null;
  ownerUuid: string | null;
  ownerName: string | null;
  amount: string;
  txnCount: number;
}

export interface MeOverview {
  uuid: string;
  /** Sum of the player's own PERSONAL accounts. Never business or government money. */
  myBalance: string;
  personalCount: number;
  groups: AccountGroup[];
  balance: {
    range: DayRange;
    points: { day: string; balance: string }[];
    /** Change over the range, and as a fraction of the opening balance. */
    change: string | null;
    changeFraction: number | null;
    coverage: RangeCoverage;
  };
  month: { month: string; current: MonthFlows; previous: MonthFlows; coverage: RangeCoverage };
  topSources: CounterpartyTotal[];
  topDestinations: CounterpartyTotal[];
  counterpartyCoverage: RangeCoverage;
  recent: FeedRow[];
}

function counterpartyTotal(r: TopCounterpartyRow): CounterpartyTotal {
  const name = r.display_name && !/^[0-9a-f-]{36}$/i.test(r.display_name) ? r.display_name : r.owner_name ?? `Account #${r.counterparty_id}`;
  return {
    accountId: r.counterparty_id, accountType: r.account_type, name, firmId: r.firm_id, firmName: r.firm_name,
    ownerUuid: r.owner_uuid, ownerName: r.owner_name, amount: r.amount, txnCount: r.txn_count,
  };
}

const TOP_LIMIT = 5;
export const RECENT_LIMIT = 10;

/**
 * Everything the /me overview shows, cached per viewer for 30 s under
 * `me:<uuid>:<range>`. Cold cost: up to 8 queries (coverage, relationships, firm
 * roles, daily nets, monthly flows, counterparties, recent activity).
 */
export async function getMeOverview(viewer: Viewer, uuid: string, range: DayRange, now: Date = new Date()): Promise<MeOverview> {
  const key = `me:${uuid}:${range.from}..${range.to}${viewerSuffix(viewer, uuid)}${canReadAccounts(viewer) ? '' : ':norbac'}`;
  return memo(key, ME_CACHE_MS, () => computeOverview(viewer, uuid, range, now), { maxStaleMs: ME_MAX_STALE_MS });
}

/** The balance at the rollup's mark and the daily nets after `from`, from one snapshot. */
function balanceHistory(ids: readonly number[], from: string) {
  return inConsistentSnapshot(async (conn) => ({
    atMark: await balanceAtRollupMark(ids, conn),
    nets: await selectAccountNetSince(ids, addDays(from, 1), conn),
  }));
}

async function computeOverview(viewer: Viewer, uuid: string, range: DayRange, now: Date): Promise<MeOverview> {
  const today = utcDay(now);
  const thisMonth = monthOf(today);
  const lastMonth = addMonths(thisMonth, -1);
  const monthRange = { from: monthFirstDay(lastMonth), to: today };
  const [map, mine, roles] = await Promise.all([coverageMap(), personalAccounts(viewer, uuid), firmRolesFor(uuid)]);
  const { all: accounts, accounts: personal, ids, balance: current } = mine;

  const balanceCoverage = coverageOf(map, 'account_day', { from: range.from, to: range.to > today ? range.to : today });
  const flowCoverage = coverageOf(map, 'account_day', monthRange);
  const flowPart = coveredPart(flowCoverage, monthRange);
  const pairCoverage = coverageOf(map, 'pair_month', { from: monthFirstDay(thisMonth), to: today });
  const [history, flows, top, recent, units] = await Promise.all([
    balanceCoverage.covered && ids.length ? balanceHistory(ids, range.from) : Promise.resolve(null),
    flowPart ? selectMonthlyFlowGroups(ids, flowPart.from, flowPart.to) : Promise.resolve([]),
    pairCoverage.coveredTo ? selectTopCounterparties(ids, monthFirstDay(thisMonth), monthFirstDay(thisMonth), TOP_LIMIT) : Promise.resolve([]),
    selectPostings({
      accounts: personal.map(subjectOf), beforeTxnId: null, fromTxnId: null, conditions: [],
      categories: null, counterpartyIds: null, texts: [], order: 'recent', limit: RECENT_LIMIT,
    }),
    govUnitsForAccounts(accounts.filter((a) => a.type === 'GOVERNMENT').map((a) => a.id)),
  ]);

  const points = history ? deriveBalances(history.atMark, history.nets, range) : [];
  const opening = points[0] ? parseMoney(points[0].balance) : null;
  const months = summariseMonths(flows);
  return {
    uuid,
    myBalance: toDbString(current),
    personalCount: personal.length,
    groups: groupAccounts(accounts, uuid, roles, units),
    balance: {
      range,
      points,
      change: opening === null ? null : toDbString(current - opening),
      changeFraction: opening === null ? null : changeFraction(current, opening),
      coverage: balanceCoverage,
    },
    month: { month: thisMonth, current: monthOrEmpty(months, thisMonth), previous: monthOrEmpty(months, lastMonth), coverage: flowCoverage },
    topSources: top.filter((t) => t.side === 'in').map(counterpartyTotal),
    topDestinations: top.filter((t) => t.side === 'out').map(counterpartyTotal),
    counterpartyCoverage: pairCoverage,
    recent: recent.map(toFeedRow),
  };
}
