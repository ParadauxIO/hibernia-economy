import 'server-only';
import { headers } from 'next/headers';
import { sql, type Kysely } from 'kysely';
import { db, uuidToBin } from '@/lib/db';
import type { Viewer } from '@/lib/auth/viewer';
import { auditRole, hasFirmFinancialAccess } from '@/lib/auth/access';
import { hasPermission } from '@/lib/auth/policy';
import { recordAuditWrite, type AuditWriteKind } from '@/lib/metrics';
import { redis, tenantKey } from '@/lib/redis';
import { serializeAuditValue } from '@/lib/auditDiff';
import {
  RELATIONSHIP_READ_WINDOW_MS,
  memoryThrottleStore,
  redisThrottleStore,
  relationshipReadKey,
  type ThrottleStore,
} from '@/lib/auditThrottle';

// The explorer's audit trail (explorer_audit, V3 + V44). Three kinds of row:
//   * views: privileged reads of other players' data (auditView), action 'view';
//   * mutations: admin changes with the values before and after (auditMutation);
//   * relationship reads: GOVERNMENT and BUSINESS accounts read through an
//     account or firm relationship rather than a global `.all` permission
//     (auditRelationshipRead), throttled to one row per viewer, account and hour.
// Views and relationship reads are fail-open: a failure is logged and counted in
// explorer_audit_writes_total{outcome="error"}, and never fails the request.
// A mutation written inside the change's own transaction (auditMutation with an
// executor) is fail-closed: AuditWriteError rolls the change back. A mutation
// whose change is already committed (REST calls) returns a note instead of
// throwing.

export type AuditTargetType =
  | 'account' | 'transaction' | 'firm' | 'player' | 'chestshop' | 'global'
  | 'group' | 'role' | 'api_key' | 'webhook' | 'feature_flag' | 'direct_debit' | 'account_redirect'
  | 'developer_app' | 'app_grant';

type SignedIn = Extract<Viewer, { anon: false }>;

interface AuditRow {
  viewer: SignedIn;
  method: string;
  path: string;
  action: string;
  targetType: AuditTargetType;
  targetId: string | null;
  outcome: number;
  sourceIp: string | null;
  before?: unknown;
  after?: unknown;
}

const MAX_TARGET_ID = 64;
const MAX_PATH = 255;
const MAX_ACTION = 48;

function rowValues(r: AuditRow) {
  return sql`(${r.viewer.keycloakSub},
    ${r.viewer.minecraftUuid ? uuidToBin(r.viewer.minecraftUuid) : null},
    ${r.viewer.minecraftName},
    ${auditRole(r.viewer)},
    ${r.action.slice(0, MAX_ACTION)},
    ${r.method}, ${r.path.slice(0, MAX_PATH)}, ${r.targetType}, ${r.targetId?.slice(0, MAX_TARGET_ID) ?? null},
    ${r.outcome}, ${r.sourceIp},
    ${serializeAuditValue(r.before)}, ${serializeAuditValue(r.after)})`;
}

/**
 * Thrown when the audit row for a change made inside the Explorer's own
 * database transaction cannot be written. The transaction rolls back, so the
 * change was not made.
 */
export class AuditWriteError extends Error {
  constructor(options?: ErrorOptions) {
    super('The change was not made: it could not be recorded in the audit log. Try again.', options);
    this.name = 'AuditWriteError';
  }
}

/**
 * What an action tells the admin when the change was already committed (through
 * the REST API, say) and only its audit row failed. It is a success with a note,
 * never a failure: a retry would repeat the change.
 */
export const AUDIT_NOTE = 'The change was made, but it could not be recorded in the audit log. Check the audit log before repeating it.';

/**
 * Views and relationship reads are fail-open: a failed insert is logged and
 * counted and the page still works. A mutation row has two modes (see
 * {@link auditMutation}); `failClosed` is the in-transaction one.
 */
async function insertRows(kind: AuditWriteKind, rows: readonly AuditRow[], failClosed = false, exec: Kysely<any> = db): Promise<boolean> { // eslint-disable-line @typescript-eslint/no-explicit-any
  if (rows.length === 0) return true;
  try {
    await sql`
      INSERT INTO explorer_audit
        (actor_sub, actor_uuid_bin, actor_name, actor_role, action,
         method, path, target_type, target_id, outcome, source_ip, before_json, after_json)
      VALUES ${sql.join(rows.map(rowValues))}
    `.execute(exec);
    recordAuditWrite(kind, 'ok');
    return true;
  } catch (err) {
    recordAuditWrite(kind, 'error');
    if (failClosed) {
      console.warn('[audit] insert failed; rolling the change back:', err);
      throw new AuditWriteError({ cause: err });
    }
    console.error('[audit] insert failed:', err);
    return false;
  }
}

/**
 * Low-level insert for one audit row. Prefer {@link auditView},
 * {@link auditMutation} or {@link auditRelationshipRead}. Fail-open.
 */
export async function audit(args: {
  viewer: SignedIn;
  method: string;
  path: string;
  targetType: AuditTargetType;
  targetId: string | null;
  outcome: number;
  sourceIp: string | null;
  action?: string;
  before?: unknown;
  after?: unknown;
}): Promise<void> {
  const kind: AuditWriteKind = args.before !== undefined || args.after !== undefined || args.method !== 'GET' ? 'mutation' : 'view';
  await insertRows(kind, [{ ...args, action: args.action ?? (args.method === 'GET' ? 'view' : 'other') }]);
}

/** The caller's address from the trusted gateway headers, or null. */
async function sourceIp(): Promise<string | null> {
  try {
    const h = await headers();
    // Only the address the trusted Envoy gateway sets is used. Every other
    // forwarding header is client-controlled, so a caller could otherwise forge
    // the source IP recorded against their own audited actions (same reasoning
    // as the rate-limiter, ADT-15/124). Without it the row records no address.
    return h.get('x-envoy-external-address')?.trim() || null;
  } catch {
    return null; // headers() unavailable outside a request
  }
}

/**
 * Records a privileged view from an RSC page or route. No-op for anonymous
 * viewers (only authenticated, privilege-gated accesses are auditable). Fail-open.
 */
export async function auditView(
  viewer: Viewer,
  opts: {
    path: string;
    targetType: AuditTargetType;
    targetId?: string | null;
    method?: string;
    outcome?: number;
    /** Defaults to 'view' for GET and 'other' otherwise. Mutations should use auditMutation. */
    action?: string;
  },
): Promise<void> {
  if (viewer.anon) return;
  const method = opts.method ?? 'GET';
  await audit({
    viewer,
    method,
    path: opts.path,
    action: opts.action ?? (method === 'GET' ? 'view' : 'other'),
    targetType: opts.targetType,
    targetId: opts.targetId ?? null,
    outcome: opts.outcome ?? 200,
    sourceIp: await sourceIp(),
  });
}

/**
 * Records one admin change with what it changed. Call it after the change
 * succeeded, with the value as it was read just before (`before`) and as the
 * write returned or left it (`after`). Either may be null: a create has no
 * before, a delete no after. Values are stored as JSON, capped at 16 KiB each.
 *
 * Pass `executor` (the transaction the change is made in) for a change to the
 * Explorer's own database: the row is written in that transaction and, if it
 * cannot be, throws {@link AuditWriteError} so the change rolls back. Without
 * it the change is already committed (a REST call): a failed insert is logged
 * at error level and the note {@link AUDIT_NOTE} is returned for the action to
 * show next to its success; it is null when the row was written.
  */
export async function auditMutation(
  viewer: Viewer,
  opts: {
    /** Stable verb, e.g. 'account.rename', 'group.roles.update'. Shown and filtered on /admin/audit. */
    action: string;
    /** The tool that made the change, e.g. '/admin/accounts/rename'. */
    path: string;
    targetType: AuditTargetType;
    targetId: string | number | null;
    before: unknown;
    after: unknown;
    outcome?: number;
  },
  executor?: Kysely<any>, // eslint-disable-line @typescript-eslint/no-explicit-any
): Promise<string | null> {
  if (viewer.anon) return null;
  const ok = await insertRows('mutation', [{
    viewer,
    method: 'POST',
    path: opts.path,
    action: opts.action,
    targetType: opts.targetType,
    targetId: opts.targetId === null ? null : String(opts.targetId),
    outcome: opts.outcome ?? 200,
    sourceIp: await sourceIp(),
    before: opts.before ?? null,
    after: opts.after ?? null,
  }], executor !== undefined, executor);
  return ok ? null : AUDIT_NOTE;
}

/** An account read through a relationship. */
export interface RelationshipReadTarget {
  accountId: number;
  /** The account's AccountType. Only GOVERNMENT and BUSINESS reads are recorded. */
  accountType: string;
}

const fallbackThrottle = memoryThrottleStore();
let throttle: ThrottleStore = redisThrottleStore(() => redis(), fallbackThrottle, tenantKey);

/** Test hook: swap the throttle store (unit tests use memoryThrottleStore). */
export function setRelationshipReadThrottleForTests(store: ThrottleStore | null): void {
  throttle = store ?? redisThrottleStore(() => redis(), fallbackThrottle, tenantKey);
}

/** True when a global permission, not a relationship, already lets the viewer read this account type. */
export function readCoveredByGlobalPermission(viewer: Viewer, accountType: string): boolean {
  if (hasPermission(viewer, 'account.read.all')) return true;
  if (accountType === 'GOVERNMENT') return hasPermission(viewer, 'government.read.all');
  if (accountType === 'BUSINESS') return hasPermission(viewer, 'firm.financials.read.all');
  return false;
}

/**
 * Records that `viewer` read private data of a GOVERNMENT or BUSINESS account
 * through a relationship: ownership, direct account access, an LP group grant,
 * or firm finance access (spec §1.6, §10.1, §12).
 *
 * Call it after your access check has passed and you are about to render the
 * account's private data (history, totals, reports). Pass one target or every
 * account a page aggregates; one INSERT covers them all.
 *
 * It decides on its own what to record, so callers don't need to filter:
 *   * anonymous viewers, PERSONAL and SYSTEM accounts are skipped;
 *   * reads covered by a global permission are skipped (`account.read.all`,
 *     plus `government.read.all` for GOVERNMENT and `firm.financials.read.all`
 *     for BUSINESS): those are not relationship reads;
 *   * each viewer/account pair is recorded at most once per clock hour, shared
 *     across pods through Redis (per pod if Redis is unavailable).
 *
 * Rows have action 'relationship.read', target_type 'account', and target_id
 * the account id. Fail-open: it never throws and never blocks the page for
 * longer than one INSERT.
 *
 * @param path the route that read it, e.g. `/gov/accounts` or `/accounts/[id]`.
 *
 * @example
 *   if (await canViewAccount(id, viewer)) {
 *     await auditRelationshipRead(viewer, { accountId: id, accountType: account.account_type }, `/accounts/${id}`);
 *   }
 */
export async function auditRelationshipRead(
  viewer: Viewer,
  target: RelationshipReadTarget | readonly RelationshipReadTarget[],
  path = '/accounts/[id]',
): Promise<void> {
  if (viewer.anon) return;
  const targets = (Array.isArray(target) ? target : [target]) as readonly RelationshipReadTarget[];
  const now = new Date();
  const seen = new Set<number>();
  const rows: AuditRow[] = [];
  let ip: string | null | undefined;
  try {
    for (const t of targets) {
      if (!Number.isSafeInteger(t.accountId) || seen.has(t.accountId)) continue;
      seen.add(t.accountId);
      if (t.accountType !== 'GOVERNMENT' && t.accountType !== 'BUSINESS') continue;
      if (readCoveredByGlobalPermission(viewer, t.accountType)) continue;
      const key = relationshipReadKey(viewer.keycloakSub, 'account', String(t.accountId), now);
      if (!await throttle.claim(key, RELATIONSHIP_READ_WINDOW_MS)) {
        recordAuditWrite('relationship', 'throttled');
        continue;
      }
      ip ??= await sourceIp();
      rows.push({
        viewer,
        method: 'GET',
        path,
        action: 'relationship.read',
        targetType: 'account',
        targetId: String(t.accountId),
        outcome: 200,
        sourceIp: ip,
      });
    }
  } catch (err) {
    recordAuditWrite('relationship', 'error');
    console.warn('[audit] relationship read throttle failed:', err);
    return;
  }
  await insertRows('relationship', rows);
}

/**
 * Records a read of a firm's financials (the Financials tab, the statements
 * export). Access comes from one of two places, and each is recorded its own
 * way: a firm finance relationship (the viewer's own firm) is a relationship
 * read of the firm's accounts; `firm.financials.read.all` alone is a
 * privileged view of the firm. Call it after the access check has passed.
 */
export async function auditFirmFinancialsRead(
  viewer: Viewer,
  firm: { firm_id: number },
  accounts: readonly RelationshipReadTarget[],
  path: string,
): Promise<void> {
  if (viewer.anon) return;
  const viaRelationship = hasPermission(viewer, 'firm.financials.read') && !!viewer.minecraftUuid
    && await hasFirmFinancialAccess(firm.firm_id, viewer.minecraftUuid);
  if (viaRelationship) {
    await auditRelationshipRead(viewer, accounts, path);
    return;
  }
  await auditView(viewer, { path, targetType: 'firm', targetId: String(firm.firm_id) });
}
