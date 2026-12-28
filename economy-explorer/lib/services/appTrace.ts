import 'server-only';
import { isIP } from 'node:net';
import { auditView, type AuditTargetType } from '@/lib/audit';
import { requirePermission } from '@/lib/auth/access';
import type { Viewer } from '@/lib/auth/viewer';
import { isFeatureEnabled } from '@/lib/featureFlags';
import {
  findAppsForSearch, findPlayerUuidByName, findTracedKey, listActivity, listAddressUsers, listKeysOnSeveralAddresses,
  listSeenAddresses, SEEN_LIMIT, type ActivityCursor, type ActivitySubject,
} from '@/lib/sql/apiActivity';
import { ACTIVITY_LOG_FLAG, one, type Params } from '@/lib/services/developerAppsAdmin';
import { isDecimalId, isUuid } from '@/lib/util/ids';

// Tracing for holders of apps.trace. Every function checks that permission before
// its first query, and every view is recorded. The audit row never holds an
// address: the audit log is readable without apps.trace.

export const SEARCH_TYPES = [
  { value: 'ip', label: 'IP address' },
  { value: 'player', label: 'Player' },
  { value: 'app', label: 'App' },
  { value: 'key', label: 'API key' },
  { value: 'txn', label: 'Transaction' },
] as const;
export type SearchType = (typeof SEARCH_TYPES)[number]['value'];

const NAME_RE = /^\.?[A-Za-z0-9_]{1,16}$/;

/**
 * An address in the one spelling REST stores (its ClientAddress): shortened
 * lower-case IPv6, and an IPv4 address carried in IPv6 as plain IPv4.
 */
export function canonicalAddress(value: string): string | null {
  const family = isIP(value);
  if (family !== 6) return family === 4 ? value : null;
  if (value.includes('%')) return null;
  const short = new URL(`http://[${value}]`).hostname.slice(1, -1);
  const mapped = /^::ffff:([0-9a-f]{1,4}):([0-9a-f]{1,4})$/.exec(short);
  if (!mapped) return short;
  const [high, low] = [parseInt(mapped[1]!, 16), parseInt(mapped[2]!, 16)];
  return [high >> 8, high & 255, low >> 8, low & 255].join('.');
}

type Resolved =
  | { subject: ActivitySubject; audit: { targetType: AuditTargetType; targetId: string | null } }
  | { error: string };

async function resolve(type: SearchType, term: string): Promise<Resolved> {
  switch (type) {
    case 'ip': {
      const address = canonicalAddress(term);
      if (!address) return { error: 'Enter a full IPv4 or IPv6 address.' };
      return { subject: { kind: 'ip', value: address }, audit: { targetType: 'global', targetId: null } };
    }
    case 'player': {
      const uuid = isUuid(term) ? term.toLowerCase() : NAME_RE.test(term) ? await findPlayerUuidByName(term) : null;
      if (!uuid) return { error: 'No player has that name or UUID.' };
      return { subject: { kind: 'player', value: uuid }, audit: { targetType: 'player', targetId: uuid } };
    }
    case 'app': {
      const apps = await findAppsForSearch(term);
      const [app, other] = apps;
      if (!app) return { error: 'No app has that name or id.' };
      if (other) return { error: 'More than one app has that name. Search by the app id from its page.' };
      return { subject: { kind: 'app', value: app.appId }, audit: { targetType: 'developer_app', targetId: app.publicId } };
    }
    case 'key': {
      const id = /^#?(\d{1,10})$/.exec(term)?.[1];
      if (!id || Number(id) < 1) return { error: 'Enter a key number.' };
      return { subject: { kind: 'key', value: Number(id) }, audit: { targetType: 'api_key', targetId: String(Number(id)) } };
    }
    case 'txn': {
      const id = term.replace(/^#/, '');
      if (!isDecimalId(id)) return { error: 'Enter a transaction number.' };
      return { subject: { kind: 'txn', value: id }, audit: { targetType: 'transaction', targetId: id } };
    }
  }
}

export async function searchActivity(viewer: Viewer, params: Params) {
  requirePermission(viewer, 'apps.trace');
  const type: SearchType = SEARCH_TYPES.find((t) => t.value === one(params.type))?.value ?? 'ip';
  const term = one(params.q);
  const cursor: ActivityCursor = {};
  const after = one(params.after);
  const before = one(params.before);
  if (isDecimalId(after)) cursor.after = after;
  else if (isDecimalId(before)) cursor.before = before;

  const resolved = term ? await resolve(type, term) : null;
  const found = resolved && 'subject' in resolved ? resolved : null;
  await auditView(viewer, { path: '/admin/apps/activity', ...(found?.audit ?? { targetType: 'global' }) });
  const [loggingOn, result, addressUsers, sharedKeys] = await Promise.all([
    isFeatureEnabled(ACTIVITY_LOG_FLAG),
    found ? listActivity(found.subject, cursor) : null,
    found?.subject.kind === 'ip' ? listAddressUsers(found.subject.value) : null,
    term ? null : listKeysOnSeveralAddresses(),
  ]);
  return {
    type, term, loggingOn, result, sharedKeys,
    error: resolved && 'error' in resolved ? resolved.error : null,
    addressUsers: addressUsers?.slice(0, SEEN_LIMIT) ?? null,
    addressUsersCut: (addressUsers?.length ?? 0) > SEEN_LIMIT,
  };
}

/** The trace half of /admin/api-keys/[id]. Null when there is no such key. */
export async function getKeyTrace(viewer: Viewer, id: string) {
  requirePermission(viewer, 'api_keys.read');
  requirePermission(viewer, 'apps.trace');
  if (!/^[1-9]\d{0,9}$/.test(id)) return null;
  const key = await findTracedKey(Number(id));
  if (!key) return null;
  await auditView(viewer, { path: '/admin/api-keys/[id]/trace', targetType: 'api_key', targetId: id });
  const [activity, seen, loggingOn] = await Promise.all([
    listActivity({ kind: 'key', value: key.keyId }, {}, 20),
    listSeenAddresses('KEY', key.keyId),
    isFeatureEnabled(ACTIVITY_LOG_FLAG),
  ]);
  return { key, activity, loggingOn, seen: seen.slice(0, SEEN_LIMIT), seenCut: seen.length > SEEN_LIMIT };
}
