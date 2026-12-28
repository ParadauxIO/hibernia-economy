import 'server-only';
import { BlockList, isIP } from 'node:net';
import { auditMutation, auditView } from '@/lib/audit';
import { hasPermission } from '@/lib/auth/policy';
import { requirePermission } from '@/lib/auth/access';
import type { Viewer } from '@/lib/auth/viewer';
import { ForbiddenError } from '@/lib/errors';
import { isFeatureEnabled } from '@/lib/featureFlags';
import { listActivity, listSeenAddresses, SEEN_LIMIT } from '@/lib/sql/apiActivity';
import {
  findAdminApp, findVersionContacts, listApps, listDeclaredAddresses, listDomains, listGrants,
  listReviewQueue, listSuspensionHistory, listTermsAcceptances, listVersions, QUEUE_LIMIT,
  type AdminApp, type AppStatus, type VersionRow,
} from '@/lib/sql/developerAppsAdmin';
import {
  clearAddressExemption, decideAppVersion, resumeApp, setAddressExemption, suspendApp, type ReviewDecision,
} from '@/lib/treasuryApps';
import { isUuid } from '@/lib/util/ids';

export const ACTIVITY_LOG_FLAG = 'treasury.api_activity_log';
const RECENT_ACTIVITY = 20;

export type Params = Record<string, string | string[] | undefined>;
export const one = (value: Params[string]) => (typeof value === 'string' ? value.trim().slice(0, 100) : '');

const STATUSES: readonly AppStatus[] = ['ACTIVE', 'SUSPENDED', 'DELETED'];

export async function getAppsIndex(viewer: Viewer, params: Params) {
  // The permission comes first: V79 seeds it, so it also proves the tables exist.
  requirePermission(viewer, 'apps.review');
  const q = one(params.q);
  const status = STATUSES.find((s) => s === one(params.status)) ?? null;
  const asked = Number(one(params.page));
  const page = Number.isSafeInteger(asked) && asked > 1 ? Math.min(asked, 10_000) : 1;
  await auditView(viewer, { path: '/admin/apps', targetType: 'global' });
  const [queue, apps] = await Promise.all([listReviewQueue(), listApps(q, status, page)]);
  return {
    queue: queue.slice(0, QUEUE_LIMIT), queueCut: queue.length > QUEUE_LIMIT,
    apps: apps.rows, more: apps.more, q, status, page,
  };
}

/** Whether `ip` falls in any of the ranges, each `address/prefix`. */
export function inRanges(ip: string, ranges: readonly string[]): boolean {
  const family = isIP(ip);
  if (!family) return false;
  const list = new BlockList();
  for (const range of ranges) {
    const [address = '', prefix = ''] = range.split('/');
    const kind = isIP(address);
    const bits = Number(prefix);
    if (!kind || !prefix || !Number.isInteger(bits) || bits < 0 || bits > (kind === 4 ? 32 : 128)) continue;
    list.addSubnet(address, bits, kind === 4 ? 'ipv4' : 'ipv6');
  }
  return list.check(ip, family === 4 ? 'ipv4' : 'ipv6');
}

/**
 * The version a reviewer is deciding on, and the one to set it beside: the
 * approved one, or with nothing approved or waiting, the newest, which is what
 * the app then runs on. `versions` is newest first.
 */
export function versionsToCompare(versions: readonly VersionRow[], liveVersionId: number | null) {
  const pending = versions.find((v) => v.state === 'SUBMITTED') ?? null;
  const approved = versions.find((v) => v.versionId === liveVersionId) ?? null;
  return { pending, approved, current: approved ?? (pending ? null : versions[0] ?? null) };
}

async function traceOf(app: AdminApp, current: VersionRow | null, pending: VersionRow | null) {
  const [contacts, declared, seen, grants, activity, loggingOn] = await Promise.all([
    findVersionContacts(app.appId, [current, pending].flatMap((v) => (v ? [v.versionId] : []))),
    listDeclaredAddresses(app.appId),
    listSeenAddresses('APP', app.appId),
    listGrants(app.appId),
    listActivity({ kind: 'app', value: app.appId }, {}, RECENT_ACTIVITY),
    isFeatureEnabled(ACTIVITY_LOG_FLAG),
  ]);
  const ranges = declared.filter((d) => d.removedAt === null).map((d) => d.cidr);
  return {
    contacts: {
      current: contacts.find((c) => c.versionId === current?.versionId) ?? null,
      pending: contacts.find((c) => c.versionId === pending?.versionId) ?? null,
    },
    declared, grants, activity, loggingOn,
    seen: seen.slice(0, SEEN_LIMIT).map((s) => ({ ...s, declared: inRanges(s.sourceIp, ranges) })),
    seenCut: seen.length > SEEN_LIMIT,
  };
}

/** One app, holding only what the viewer's apps.* permissions allow. Null when there is no such app. */
export async function getAppDetail(viewer: Viewer, publicId: string) {
  const review = hasPermission(viewer, 'apps.review');
  const suspend = hasPermission(viewer, 'apps.suspend');
  const trace = hasPermission(viewer, 'apps.trace');
  if (viewer.anon || !(review || suspend || trace)) throw new ForbiddenError();
  if (!isUuid(publicId)) return null;
  const app = await findAdminApp(publicId);
  if (!app) return null;
  await auditView(viewer, {
    path: trace ? '/admin/apps/[appId]/trace' : '/admin/apps/[appId]',
    targetType: 'developer_app', targetId: app.publicId,
  });
  const [versions, terms, domains, history] = await Promise.all([
    listVersions(app.appId), listTermsAcceptances(app.appId), listDomains(app.appId), listSuspensionHistory(app.appId),
  ]);
  const { pending, approved, current } = versionsToCompare(versions, app.liveVersionId);
  const own = app.responsibleUuid.toLowerCase() === viewer.minecraftUuid?.toLowerCase();
  return {
    app, terms, domains, history,
    // Without apps.review, only the name of the app is shown from its versions.
    review: review ? { versions, pending, approved, current } : null,
    trace: trace ? await traceOf(app, current, pending) : null,
    can: { review, suspend, decide: review && !own && pending !== null && app.status !== 'DELETED', own },
  };
}

export type AppDetail = NonNullable<Awaited<ReturnType<typeof getAppDetail>>>;

// ── Changes ─────────────────────────────────────────────────────────────────
// lib/actions/admin-apps checks the input. Each change checks its permission,
// reads what it replaces, asks REST (which repeats its own checks) and records it.

/** Why nothing was changed, or the change made (with a note if it could not be audited). */
export type ChangeOutcome = { refused: string } | { note: string | null };

const GONE: ChangeOutcome = { refused: 'That app no longer exists.' };

export async function decideVersion(viewer: Viewer, appId: string, versionId: number, decision: ReviewDecision, note: string): Promise<ChangeOutcome> {
  requirePermission(viewer, 'apps.review');
  const app = await findAdminApp(appId);
  if (!app || app.status === 'DELETED') return GONE;
  if (app.responsibleUuid.toLowerCase() === viewer.minecraftUuid?.toLowerCase()) return { refused: 'You cannot review your own app.' };
  const version = (await listVersions(app.appId)).find((v) => v.versionId === versionId);
  if (version?.state !== 'SUBMITTED') return { refused: 'That version is no longer waiting for review. Reload the page.' };
  await decideAppVersion(app.publicId, versionId, { decision, ...(note ? { note } : {}) });
  return {
    note: await auditMutation(viewer, {
      action: 'developer_app.review', path: '/admin/apps/[appId]', targetType: 'developer_app', targetId: app.publicId,
      before: { versionId, name: version.name, state: version.state },
      after: { versionId, decision, note: note || null },
    }),
  };
}

const CHANGES = {
  suspend: {
    action: 'developer_app.suspend', write: suspendApp,
    before: (app: AdminApp) => ({ status: app.status }),
    after: (reason: string) => ({ status: 'SUSPENDED', reason }),
  },
  resume: {
    action: 'developer_app.resume', write: resumeApp,
    before: (app: AdminApp) => ({ status: app.status, reason: app.statusReason }),
    after: (reason: string) => ({ status: 'ACTIVE', reason }),
  },
  exempt: {
    action: 'developer_app.address_exemption', write: setAddressExemption,
    before: (app: AdminApp) => ({ exempt: app.addressExemptReason !== null }),
    after: (reason: string) => ({ exempt: true, reason }),
  },
  unexempt: {
    action: 'developer_app.address_exemption', write: clearAddressExemption,
    before: (app: AdminApp) => ({ exempt: app.addressExemptReason !== null, reason: app.addressExemptReason }),
    after: (reason: string) => ({ exempt: false, reason }),
  },
} as const;
export type AppChange = keyof typeof CHANGES;

/** Suspend, resume or change the address exemption. Each takes a reason. */
export async function changeApp(viewer: Viewer, appId: string, change: AppChange, reason: string): Promise<ChangeOutcome> {
  requirePermission(viewer, 'apps.suspend');
  const app = await findAdminApp(appId);
  if (!app || app.status === 'DELETED') return GONE;
  const { action, write, before, after } = CHANGES[change];
  await write(app.publicId, reason);
  return {
    note: await auditMutation(viewer, {
      action, path: '/admin/apps/[appId]', targetType: 'developer_app', targetId: app.publicId,
      before: before(app), after: after(reason),
    }),
  };
}
