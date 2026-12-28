import 'server-only';
import { sql, type RawBuilder } from 'kysely';
import { binToUuid, db, uuidToBin } from '@/lib/db';

// Reads of api_activity and api_address_usage (V79). Both tables are only read by
// holders of apps.trace, which V79 seeds, so callers check that permission before
// calling anything here. api_activity can grow without bound: every search names
// its index, pages by activity_id and never counts the table.

export const ACTIVITY_PAGE_SIZE = 50;
export const SEEN_LIMIT = 100;

export type ActivitySubject =
  | { kind: 'ip'; value: string }
  | { kind: 'player'; value: string }
  | { kind: 'app'; value: number }
  | { kind: 'key'; value: number }
  | { kind: 'txn'; value: string };

export interface ActivityRow {
  id: string;
  at: Date;
  method: string;
  route: string;
  outcome: number;
  keyId: number | null;
  appPublicId: string | null;
  appName: string | null;
  grantPublicId: string | null;
  authorityUuid: string | null;
  authorityName: string | null;
  txnId: string | null;
  sourceIp: string | null;
  userAgent: string | null;
}

export interface ActivityPage {
  rows: ActivityRow[];
  /** Cursor for the next older page, or null on the last one. */
  olderThan: string | null;
  /** Cursor for the next newer page, or null on the first one. */
  newerThan: string | null;
}

/** `before` reads older rows than the cursor, `after` newer ones. Ids are decimal text (BIGINT). */
export interface ActivityCursor { before?: string | undefined; after?: string | undefined }

function source(subject: ActivitySubject): { index: RawBuilder<unknown>; where: RawBuilder<unknown> } {
  switch (subject.kind) {
    case 'ip': return { index: sql`idx_activity_ip`, where: sql`t.source_ip = ${subject.value}` };
    case 'player': return { index: sql`idx_activity_authority`, where: sql`t.authority_uuid_bin = ${uuidToBin(subject.value)}` };
    case 'app': return { index: sql`idx_activity_app`, where: sql`t.app_id = ${subject.value}` };
    case 'key': return { index: sql`idx_activity_key`, where: sql`t.key_id = ${subject.value}` };
    case 'txn': return { index: sql`idx_activity_txn`, where: sql`t.txn_id = ${subject.value}` };
  }
}

interface RawActivity {
  id: string;
  at: Date;
  method: string;
  route: string;
  outcome: number;
  key_id: number | null;
  app_public_id: string | null;
  app_name: string | null;
  grant_public_id: string | null;
  authority: Buffer | null;
  authority_name: string | null;
  txn_id: string | null;
  source_ip: string | null;
  user_agent: string | null;
}

/** An app's name: the approved version's, else the newest one's. */
export const appName = (app: RawBuilder<unknown>): RawBuilder<string | null> => sql<string | null>`COALESCE(
  (SELECT lv.name FROM developer_app_version lv WHERE lv.version_id = ${app}.live_version_id),
  (SELECT nv.name FROM developer_app_version nv WHERE nv.app_id = ${app}.app_id ORDER BY nv.version_id DESC LIMIT 1))`;

export function activityQuery(subject: ActivitySubject, cursor: ActivityCursor, limit: number) {
  const { index, where } = source(subject);
  const newer = cursor.after !== undefined;
  const bound = newer ? sql`AND t.activity_id > ${cursor.after}`
    : cursor.before !== undefined ? sql`AND t.activity_id < ${cursor.before}` : sql``;
  return sql<RawActivity>`
    SELECT CAST(t.activity_id AS CHAR) AS id, t.at, t.method, t.route, t.outcome, t.key_id,
           a.public_id AS app_public_id, ${appName(sql`a`)} AS app_name, g.public_id AS grant_public_id,
           t.authority_uuid_bin AS authority, p.current_name AS authority_name,
           CAST(t.txn_id AS CHAR) AS txn_id, t.source_ip, t.user_agent
      FROM api_activity t FORCE INDEX (${index})
      LEFT JOIN developer_app a ON a.app_id = t.app_id
      LEFT JOIN developer_app_grant g ON g.grant_id = t.grant_id
      LEFT JOIN economy_players p ON p.player_uuid_bin = t.authority_uuid_bin
     WHERE ${where} ${bound}
     ORDER BY t.activity_id ${newer ? sql`ASC` : sql`DESC`}
     LIMIT ${limit}`;
}

export async function listActivity(subject: ActivitySubject, cursor: ActivityCursor = {}, limit = ACTIVITY_PAGE_SIZE): Promise<ActivityPage> {
  const newer = cursor.after !== undefined;
  const found = (await activityQuery(subject, cursor, limit + 1).execute(db)).rows;
  const more = found.length > limit;
  const kept = found.slice(0, limit);
  if (newer) kept.reverse();
  const rows: ActivityRow[] = kept.map((r) => ({
    id: r.id, at: r.at, method: r.method, route: r.route, outcome: r.outcome, keyId: r.key_id,
    appPublicId: r.app_public_id, appName: r.app_name, grantPublicId: r.grant_public_id,
    authorityUuid: r.authority ? binToUuid(r.authority) : null, authorityName: r.authority_name,
    txnId: r.txn_id, sourceIp: r.source_ip, userAgent: r.user_agent,
  }));
  const first = rows[0]?.id ?? null;
  const last = rows.at(-1)?.id ?? null;
  return {
    rows,
    olderThan: (newer ? true : more) ? last : null,
    newerThan: (newer ? more : cursor.before !== undefined) ? first : null,
  };
}

export interface SeenAddress {
  sourceIp: string;
  firstSeen: Date;
  lastSeen: Date;
  requests: number;
}

/** Addresses one key or app has authenticated from, latest first. */
export async function listSeenAddresses(subject: 'KEY' | 'APP', id: number): Promise<SeenAddress[]> {
  return (await sql<SeenAddress>`
    SELECT source_ip AS sourceIp, first_seen AS firstSeen, last_seen AS lastSeen, requests
      FROM api_address_usage
     WHERE subject_type = ${subject} AND subject_id = ${id}
     ORDER BY last_seen DESC
     LIMIT ${SEEN_LIMIT + 1}`.execute(db)).rows;
}

export interface AddressUser extends SeenAddress {
  type: 'KEY' | 'APP';
  id: number;
  /** The key's owner, or the app's responsible player. */
  playerName: string | null;
  appPublicId: string | null;
  appName: string | null;
}

export function addressUsersQuery(ip: string) {
  return sql<AddressUser>`
    SELECT u.subject_type AS type, u.subject_id AS id, u.source_ip AS sourceIp,
           u.first_seen AS firstSeen, u.last_seen AS lastSeen, u.requests,
           p.current_name AS playerName, a.public_id AS appPublicId,
           IF(a.app_id IS NULL, NULL, ${appName(sql`a`)}) AS appName
      FROM api_address_usage u FORCE INDEX (idx_usage_ip)
      LEFT JOIN developer_app a ON u.subject_type = 'APP' AND a.app_id = u.subject_id
      LEFT JOIN api_keys k ON u.subject_type = 'KEY' AND k.key_id = u.subject_id
      LEFT JOIN economy_players p ON p.player_uuid_bin = COALESCE(a.responsible_uuid_bin, k.owner_uuid_bin)
     WHERE u.source_ip = ${ip}
     ORDER BY u.last_seen DESC
     LIMIT ${SEEN_LIMIT + 1}`;
}

/** Every key and app seen on one address. */
export async function listAddressUsers(ip: string): Promise<AddressUser[]> {
  return (await addressUsersQuery(ip).execute(db)).rows;
}

export interface SharedKey {
  keyId: number;
  ownerName: string | null;
  addresses: number;
  requests: string;
  lastSeen: Date;
}

export const SHARED_KEY_LIMIT = 50;

export function sharedKeysQuery() {
  return sql<SharedKey>`
    SELECT s.keyId, p.current_name AS ownerName, s.addresses, s.requests, s.lastSeen
      FROM (SELECT subject_id AS keyId, COUNT(*) AS addresses, CAST(SUM(requests) AS CHAR) AS requests, MAX(last_seen) AS lastSeen
              FROM api_address_usage FORCE INDEX (PRIMARY)
             WHERE subject_type = 'KEY'
             GROUP BY subject_id
            HAVING COUNT(*) > 1
             ORDER BY addresses DESC, lastSeen DESC
             LIMIT ${SHARED_KEY_LIMIT}) s
      LEFT JOIN api_keys k ON k.key_id = s.keyId
      LEFT JOIN economy_players p ON p.player_uuid_bin = k.owner_uuid_bin
     ORDER BY s.addresses DESC, s.lastSeen DESC`;
}

/** Keys that have authenticated from more than one address, most addresses first. */
export async function listKeysOnSeveralAddresses(): Promise<SharedKey[]> {
  return (await sharedKeysQuery().execute(db)).rows;
}

export interface TracedKey {
  keyId: number;
  keyType: string;
  ownerUuid: string;
  ownerName: string | null;
  label: string | null;
  revoked: number;
  expiresAt: Date;
}

/** The key behind /admin/api-keys/[id]. Reads api_keys.label, a V79 column. */
export async function findTracedKey(keyId: number): Promise<TracedKey | null> {
  const row = (await sql<Omit<TracedKey, 'ownerUuid'> & { owner: Buffer }>`
    SELECT k.key_id AS keyId, k.key_type AS keyType, k.owner_uuid_bin AS owner, p.current_name AS ownerName,
           k.label, k.revoked, k.expires_at AS expiresAt
      FROM api_keys k
      LEFT JOIN economy_players p ON p.player_uuid_bin = k.owner_uuid_bin
     WHERE k.key_id = ${keyId}`.execute(db)).rows[0];
  if (!row) return null;
  const { owner, ...key } = row;
  return { ...key, ownerUuid: binToUuid(owner) };
}

export async function findPlayerUuidByName(name: string): Promise<string | null> {
  const row = (await sql<{ uuid: Buffer }>`
    SELECT player_uuid_bin AS uuid FROM economy_players WHERE name_lower = ${name.toLowerCase()} LIMIT 1`.execute(db)).rows[0];
  return row ? binToUuid(row.uuid) : null;
}

/** An app by its public id or its current name. More than one row means the name is shared. */
export async function findAppsForSearch(term: string): Promise<{ appId: number; publicId: string; name: string | null }[]> {
  return (await sql<{ appId: number; publicId: string; name: string | null }>`
    SELECT a.app_id AS appId, a.public_id AS publicId, ${appName(sql`a`)} AS name
      FROM developer_app a
     WHERE a.public_id = ${term} OR ${appName(sql`a`)} = ${term}
     ORDER BY a.app_id DESC
     LIMIT 10`.execute(db)).rows;
}
