import 'server-only';
import { sql, type SqlBool, type RawBuilder } from 'kysely';
import { binToUuid, db } from '@/lib/db';
import { appName } from '@/lib/sql/apiActivity';
import { likeContains } from '@/lib/sql/tableState';

// Staff reads of the developer app tables (V79). Callers check an apps.*
// permission first: V79 seeds those, so holding one proves the tables exist.
// Contacts, addresses and grants are only read by the queries a
// service calls for apps.trace holders.

export const APPS_PAGE_SIZE = 50;
export const QUEUE_LIMIT = 100;
export const DETAIL_LIMIT = 50;

export type AppStatus = 'ACTIVE' | 'SUSPENDED' | 'DELETED';
export type VersionState = 'DRAFT' | 'SUBMITTED' | 'CHANGES_REQUESTED' | 'APPROVED' | 'REJECTED' | 'SUPERSEDED';

export interface QueueRow {
  publicId: string;
  versionId: number;
  name: string;
  responsibleName: string | null;
  firmName: string | null;
  firstReview: boolean;
  submittedAt: Date | null;
}

/** Submitted versions, the longest waiting first. */
export async function listReviewQueue(): Promise<QueueRow[]> {
  const rows = (await sql<Omit<QueueRow, 'firstReview'> & { live: number | null }>`
    SELECT a.public_id AS publicId, v.version_id AS versionId, v.name, p.current_name AS responsibleName,
           f.display_name AS firmName, a.live_version_id AS live, v.submitted_at AS submittedAt
      FROM developer_app_version v FORCE INDEX (idx_version_state)
      JOIN developer_app a ON a.app_id = v.app_id AND a.status <> 'DELETED'
      LEFT JOIN economy_players p ON p.player_uuid_bin = a.responsible_uuid_bin
      LEFT JOIN firm f ON f.firm_id = a.owner_firm_id
     WHERE v.state = 'SUBMITTED'
     ORDER BY v.submitted_at, v.version_id
     LIMIT ${QUEUE_LIMIT + 1}`.execute(db)).rows;
  return rows.map(({ live, ...r }) => ({ ...r, firstReview: live === null }));
}

export interface AppListRow {
  publicId: string;
  name: string | null;
  status: AppStatus;
  responsibleName: string | null;
  firmName: string | null;
  approved: number;
  waiting: number;
  createdAt: Date;
}

export async function listApps(q: string, status: AppStatus | null, page: number): Promise<{ rows: AppListRow[]; more: boolean }> {
  const where: RawBuilder<SqlBool>[] = [];
  if (status) where.push(sql<SqlBool>`a.status = ${status}`);
  if (q) {
    const like = likeContains(q);
    where.push(sql<SqlBool>`(a.public_id = ${q} OR p.current_name LIKE ${like} OR f.display_name LIKE ${like}
      OR EXISTS (SELECT 1 FROM developer_app_version s WHERE s.app_id = a.app_id AND s.name LIKE ${like}))`);
  }
  const rows = (await sql<AppListRow>`
    SELECT a.public_id AS publicId, ${appName(sql`a`)} AS name, a.status, p.current_name AS responsibleName,
           f.display_name AS firmName, a.live_version_id IS NOT NULL AS approved,
           EXISTS (SELECT 1 FROM developer_app_version w WHERE w.app_id = a.app_id AND w.state = 'SUBMITTED') AS waiting,
           a.created_at AS createdAt
      FROM developer_app a
      LEFT JOIN economy_players p ON p.player_uuid_bin = a.responsible_uuid_bin
      LEFT JOIN firm f ON f.firm_id = a.owner_firm_id
     ${where.length ? sql`WHERE ${sql.join(where, sql` AND `)}` : sql``}
     ORDER BY a.app_id DESC
     LIMIT ${APPS_PAGE_SIZE + 1} OFFSET ${(page - 1) * APPS_PAGE_SIZE}`.execute(db)).rows;
  return { rows: rows.slice(0, APPS_PAGE_SIZE), more: rows.length > APPS_PAGE_SIZE };
}

export interface AdminApp {
  appId: number;
  publicId: string;
  name: string | null;
  status: AppStatus;
  statusReason: string | null;
  liveVersionId: number | null;
  responsibleUuid: string;
  responsibleName: string | null;
  /** The responsible player has a linked Explorer identity. */
  linked: boolean;
  ownerFirmId: number | null;
  firmName: string | null;
  /** For a firm's app: the responsible player is the active proprietor. */
  proprietor: boolean;
  addressExemptReason: string | null;
  addressExemptByName: string | null;
  addressExemptAt: Date | null;
  createdAt: Date;
}

export async function findAdminApp(publicId: string): Promise<AdminApp | null> {
  const row = (await sql<Omit<AdminApp, 'responsibleUuid' | 'linked' | 'proprietor'> & { responsible: Buffer; linked: number; proprietor: number }>`
    SELECT a.app_id AS appId, a.public_id AS publicId, ${appName(sql`a`)} AS name, a.status,
           a.status_reason AS statusReason, a.live_version_id AS liveVersionId,
           a.responsible_uuid_bin AS responsible, p.current_name AS responsibleName,
           EXISTS (SELECT 1 FROM explorer_identity i WHERE i.player_uuid_bin = a.responsible_uuid_bin) AS linked,
           a.owner_firm_id AS ownerFirmId, f.display_name AS firmName,
           COALESCE(f.is_archived = 0 AND f.proprietor_uuid_bin = a.responsible_uuid_bin, 0) AS proprietor,
           a.address_exempt_reason AS addressExemptReason, x.current_name AS addressExemptByName,
           a.address_exempt_at AS addressExemptAt, a.created_at AS createdAt
      FROM developer_app a
      LEFT JOIN economy_players p ON p.player_uuid_bin = a.responsible_uuid_bin
      LEFT JOIN economy_players x ON x.player_uuid_bin = a.address_exempt_by
      LEFT JOIN firm f ON f.firm_id = a.owner_firm_id
     WHERE a.public_id = ${publicId}`.execute(db)).rows[0];
  if (!row) return null;
  const { responsible, linked, proprietor, ...app } = row;
  return { ...app, responsibleUuid: binToUuid(responsible), linked: Boolean(linked), proprietor: Boolean(proprietor) };
}

/** The permissions column is comma-separated text. */
const splitPermissions = (value: string): string[] => value.split(',').map((p) => p.trim()).filter(Boolean);

export interface VersionRow {
  versionId: number;
  state: VersionState;
  name: string;
  description: string;
  permissions: string[];
  permissionReason: string;
  returnUrl: string | null;
  websiteUrl: string | null;
  discordUrl: string | null;
  sourceUrl: string | null;
  hostingProvider: string;
  termsVersion: number | null;
  submittedAt: Date | null;
  reviewedByName: string | null;
  reviewedAt: Date | null;
  reviewNote: string | null;
}

/** Newest first, with the public links a reviewer opens. Holds no contact: see findVersionContacts. */
export async function listVersions(appId: number): Promise<VersionRow[]> {
  const rows = (await sql<Omit<VersionRow, 'permissions'> & { permissions: string }>`
    SELECT v.version_id AS versionId, v.state, v.name, v.description, v.permissions,
           v.permission_reason AS permissionReason, v.return_url AS returnUrl, v.website_url AS websiteUrl,
           v.discord_url AS discordUrl, v.source_url AS sourceUrl, v.hosting_provider AS hostingProvider,
           v.terms_version AS termsVersion, v.submitted_at AS submittedAt, p.current_name AS reviewedByName,
           v.reviewed_at AS reviewedAt, v.review_note AS reviewNote
      FROM developer_app_version v
      LEFT JOIN economy_players p ON p.player_uuid_bin = v.reviewed_by
     WHERE v.app_id = ${appId}
     ORDER BY v.version_id DESC
     LIMIT ${DETAIL_LIMIT}`.execute(db)).rows;
  return rows.map((v) => ({ ...v, permissions: splitPermissions(v.permissions) }));
}

export interface ContactRow {
  versionId: number;
  supportContact: string;
  discordHandle: string;
  backupContact: string;
  websiteUrl: string | null;
  discordUrl: string | null;
  sourceUrl: string | null;
}

export async function findVersionContacts(appId: number, versionIds: readonly number[]): Promise<ContactRow[]> {
  if (versionIds.length === 0) return [];
  return (await sql<ContactRow>`
    SELECT version_id AS versionId, support_contact AS supportContact, discord_handle AS discordHandle,
           backup_contact AS backupContact, website_url AS websiteUrl, discord_url AS discordUrl, source_url AS sourceUrl
      FROM developer_app_version
     WHERE app_id = ${appId} AND version_id IN (${sql.join([...versionIds])})`.execute(db)).rows;
}

export interface TermsRow { playerName: string | null; termsVersion: number; acceptedAt: Date }

export async function listTermsAcceptances(appId: number): Promise<TermsRow[]> {
  return (await sql<TermsRow>`
    SELECT p.current_name AS playerName, t.terms_version AS termsVersion, t.accepted_at AS acceptedAt
      FROM developer_terms_acceptance t
      LEFT JOIN economy_players p ON p.player_uuid_bin = t.player_uuid_bin
     WHERE t.app_id = ${appId}
     ORDER BY t.acceptance_id DESC
     LIMIT ${DETAIL_LIMIT}`.execute(db)).rows;
}

export interface DomainRow { host: string; verifiedAt: Date | null }

export async function listDomains(appId: number): Promise<DomainRow[]> {
  return (await sql<DomainRow>`
    SELECT host, verified_at AS verifiedAt FROM developer_app_domain WHERE app_id = ${appId} ORDER BY host`.execute(db)).rows;
}

export interface HistoryRow { type: string; actorName: string | null; at: Date }

/** Suspensions and resumptions, newest first. Decisions are on the versions. */
export async function listSuspensionHistory(appId: number): Promise<HistoryRow[]> {
  return (await sql<HistoryRow>`
    SELECT e.event_type AS type, p.current_name AS actorName, e.created_at AS at
      FROM developer_app_event e FORCE INDEX (idx_event_app)
      LEFT JOIN economy_players p ON p.player_uuid_bin = e.actor_uuid_bin
     WHERE e.app_id = ${appId} AND e.event_type IN ('app.suspended', 'app.resumed')
     ORDER BY e.event_id DESC
     LIMIT ${DETAIL_LIMIT}`.execute(db)).rows;
}

export interface DeclaredAddressRow {
  cidr: string;
  label: string | null;
  addedByName: string | null;
  addedAt: Date;
  removedByName: string | null;
  removedAt: Date | null;
}

/** Current ranges first, then removed ones. */
export async function listDeclaredAddresses(appId: number): Promise<DeclaredAddressRow[]> {
  return (await sql<DeclaredAddressRow>`
    SELECT d.cidr, d.label, a.current_name AS addedByName, d.added_at AS addedAt,
           r.current_name AS removedByName, d.removed_at AS removedAt
      FROM developer_app_address d
      LEFT JOIN economy_players a ON a.player_uuid_bin = d.added_by
      LEFT JOIN economy_players r ON r.player_uuid_bin = d.removed_by
     WHERE d.app_id = ${appId}
     ORDER BY d.removed_at IS NOT NULL, d.address_id DESC
     LIMIT 200`.execute(db)).rows;
}

export interface GrantRow {
  publicId: string;
  accountId: number;
  accountName: string | null;
  approverName: string | null;
  permissions: string[];
  paymentLimit: string | null;
  dailyLimit: string | null;
  status: string;
  createdAt: Date;
  lastUsedAt: Date | null;
}

export async function listGrants(appId: number): Promise<GrantRow[]> {
  const rows = (await sql<Omit<GrantRow, 'permissions'> & { permissions: string }>`
    SELECT g.public_id AS publicId, g.account_id AS accountId, ac.display_name AS accountName,
           p.current_name AS approverName, g.permissions, g.payment_limit AS paymentLimit,
           g.daily_limit AS dailyLimit, g.status, g.created_at AS createdAt, g.last_used_at AS lastUsedAt
      FROM developer_app_grant g
      LEFT JOIN accounts ac ON ac.account_id = g.account_id
      LEFT JOIN economy_players p ON p.player_uuid_bin = g.approver_uuid_bin
     WHERE g.app_id = ${appId}
     ORDER BY g.grant_id DESC
     LIMIT ${DETAIL_LIMIT}`.execute(db)).rows;
  return rows.map((g) => ({ ...g, permissions: splitPermissions(g.permissions) }));
}

