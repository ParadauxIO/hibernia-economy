import 'server-only';
import { sql } from 'kysely';
import { db, binToUuid, uuidToBin } from '@/lib/db';

// Reads behind the developer and customer pages (wiki/developer-apps.md). Pure
// queries; access decisions live in lib/services/developerApps.ts. Every table
// here except firm, accounts and economy_players needs V79, so callers pass the
// developer apps gate first. No secret column is ever selected.

export type VersionState = 'DRAFT' | 'SUBMITTED' | 'CHANGES_REQUESTED' | 'APPROVED' | 'REJECTED' | 'SUPERSEDED';
export type GrantStatus = 'PENDING' | 'ACTIVE' | 'DECLINED' | 'REVOKED' | 'EXPIRED';

/** `developer_app_version.permissions` is comma-separated. */
export function splitPermissions(value: string): string[] {
  return value.split(',').map((p) => p.trim()).filter(Boolean);
}

export interface AppRow {
  appId: number;
  publicId: string;
  ownerFirmId: number | null;
  ownerFirmName: string | null;
  responsibleUuid: string;
  responsibleName: string | null;
  status: 'ACTIVE' | 'SUSPENDED' | 'DELETED';
  statusReason: string | null;
  liveVersionId: number | null;
  addressExempt: boolean;
  /** The responsible player is still linked and, for a firm's app, still the active proprietor. */
  responsibleValid: boolean;
}

export async function selectApp(publicId: string): Promise<AppRow | null> {
  const r = await sql<{
    app_id: number; public_id: string; owner_firm_id: number | null; firm_name: string | null;
    responsible_uuid_bin: Buffer; responsible_name: string | null; status: AppRow['status'];
    status_reason: string | null; live_version_id: number | null; address_exempt: number; responsible_valid: number;
  }>`
    SELECT d.app_id, d.public_id, d.owner_firm_id, f.display_name AS firm_name, d.responsible_uuid_bin,
           p.current_name AS responsible_name, d.status, d.status_reason, d.live_version_id,
           d.address_exempt_at IS NOT NULL AS address_exempt,
           (EXISTS (SELECT 1 FROM explorer_identity i WHERE i.player_uuid_bin = d.responsible_uuid_bin)
             AND (d.owner_firm_id IS NULL
               OR (f.is_archived = 0 AND f.proprietor_uuid_bin = d.responsible_uuid_bin))) AS responsible_valid
      FROM developer_app d
      LEFT JOIN firm f ON f.firm_id = d.owner_firm_id
      LEFT JOIN economy_players p ON p.player_uuid_bin = d.responsible_uuid_bin
     WHERE d.public_id = ${publicId}
  `.execute(db);
  const row = r.rows[0];
  if (!row) return null;
  return {
    appId: Number(row.app_id), publicId: row.public_id,
    ownerFirmId: row.owner_firm_id, ownerFirmName: row.firm_name,
    responsibleUuid: binToUuid(row.responsible_uuid_bin), responsibleName: row.responsible_name,
    status: row.status, statusReason: row.status_reason,
    liveVersionId: row.live_version_id === null ? null : Number(row.live_version_id),
    addressExempt: !!Number(row.address_exempt), responsibleValid: !!Number(row.responsible_valid),
  };
}

export interface AppListRow {
  publicId: string;
  status: AppRow['status'];
  name: string | null;
  state: VersionState | null;
  live: boolean;
  ownerFirmName: string | null;
}

/** The player's apps that are not deleted, each with its newest version. */
export async function selectAppsFor(playerUuid: string): Promise<AppListRow[]> {
  const r = await sql<{
    public_id: string; status: AppRow['status']; name: string | null; state: VersionState | null;
    live: number; firm_name: string | null;
  }>`
    SELECT d.public_id, d.status, v.name, v.state, d.live_version_id IS NOT NULL AS live, f.display_name AS firm_name
      FROM developer_app d
      LEFT JOIN developer_app_version v
        ON v.version_id = (SELECT MAX(x.version_id) FROM developer_app_version x WHERE x.app_id = d.app_id)
      LEFT JOIN firm f ON f.firm_id = d.owner_firm_id
     WHERE d.responsible_uuid_bin = ${uuidToBin(playerUuid)} AND d.status <> 'DELETED'
     ORDER BY d.app_id DESC
     LIMIT 100
  `.execute(db);
  return r.rows.map((row) => ({
    publicId: row.public_id, status: row.status, name: row.name, state: row.state,
    live: !!Number(row.live), ownerFirmName: row.firm_name,
  }));
}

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
  supportContact: string;
  discordHandle: string;
  backupContact: string;
  hostingProvider: string;
  reviewNote: string | null;
}

async function selectVersion(where: ReturnType<typeof sql>): Promise<VersionRow | null> {
  const r = await sql<{
    version_id: number; state: VersionState; name: string; description: string; permissions: string;
    permission_reason: string; return_url: string | null; website_url: string | null; discord_url: string | null;
    source_url: string | null; support_contact: string; discord_handle: string; backup_contact: string;
    hosting_provider: string; review_note: string | null;
  }>`
    SELECT version_id, state, name, description, permissions, permission_reason, return_url, website_url,
           discord_url, source_url, support_contact, discord_handle, backup_contact, hosting_provider, review_note
      FROM developer_app_version
     WHERE ${where}
     ORDER BY version_id DESC
     LIMIT 1
  `.execute(db);
  const v = r.rows[0];
  return v ? {
    versionId: Number(v.version_id), state: v.state, name: v.name, description: v.description,
    permissions: splitPermissions(v.permissions), permissionReason: v.permission_reason, returnUrl: v.return_url,
    websiteUrl: v.website_url, discordUrl: v.discord_url, sourceUrl: v.source_url,
    supportContact: v.support_contact, discordHandle: v.discord_handle, backupContact: v.backup_contact,
    hostingProvider: v.hosting_provider, reviewNote: v.review_note,
  } : null;
}

export const selectNewestVersion = (appId: number) => selectVersion(sql`app_id = ${appId}`);
export const selectVersionById = (appId: number, versionId: number) =>
  selectVersion(sql`app_id = ${appId} AND version_id = ${versionId}`);

export interface CredentialRow { credentialId: number; createdAt: Date; revokedAt: Date | null }

export async function selectCredentials(appId: number): Promise<CredentialRow[]> {
  const r = await sql<{ credential_id: number; created_at: Date; revoked_at: Date | null }>`
    SELECT credential_id, created_at, revoked_at FROM developer_app_credential
     WHERE app_id = ${appId} ORDER BY revoked_at IS NOT NULL, credential_id DESC LIMIT 20
  `.execute(db);
  return r.rows.map((c) => ({ credentialId: Number(c.credential_id), createdAt: c.created_at, revokedAt: c.revoked_at }));
}

export interface AddressRow { addressId: number; cidr: string; label: string | null; addedAt: Date }

export async function selectAddresses(appId: number): Promise<AddressRow[]> {
  const r = await sql<{ address_id: number; cidr: string; label: string | null; added_at: Date }>`
    SELECT address_id, cidr, label, added_at FROM developer_app_address
     WHERE app_id = ${appId} AND removed_at IS NULL ORDER BY address_id LIMIT 100
  `.execute(db);
  return r.rows.map((a) => ({ addressId: Number(a.address_id), cidr: a.cidr, label: a.label, addedAt: a.added_at }));
}

export interface DomainRow { host: string; code: string; verifiedAt: Date | null }

export async function selectDomains(appId: number): Promise<DomainRow[]> {
  const r = await sql<{ host: string; code: string; verified_at: Date | null }>`
    SELECT host, code, verified_at FROM developer_app_domain WHERE app_id = ${appId} ORDER BY host LIMIT 50
  `.execute(db);
  return r.rows.map((d) => ({ host: d.host, code: d.code, verifiedAt: d.verified_at }));
}

export interface AppWebhookRow {
  targetUrl: string; active: boolean; consecutiveFailures: number; disabledAt: Date | null;
}

export async function selectAppWebhook(appId: number): Promise<AppWebhookRow | null> {
  const r = await sql<{ target_url: string; active: number; consecutive_failures: number; disabled_at: Date | null }>`
    SELECT target_url, active, consecutive_failures, disabled_at FROM developer_app_webhook WHERE app_id = ${appId}
  `.execute(db);
  const w = r.rows[0];
  return w ? {
    targetUrl: w.target_url, active: !!Number(w.active),
    consecutiveFailures: Number(w.consecutive_failures), disabledAt: w.disabled_at,
  } : null;
}

export interface DeliveryRow {
  eventId: number; type: string; createdAt: Date; status: 'PENDING' | 'DELIVERED' | 'FAILED';
  attempts: number; httpStatus: number | null; lastError: string | null;
}

export async function selectDeliveries(appId: number): Promise<DeliveryRow[]> {
  const r = await sql<{
    event_id: number; event_type: string; created_at: Date; delivery_status: DeliveryRow['status'];
    attempts: number; http_status: number | null; last_error: string | null;
  }>`
    SELECT event_id, event_type, created_at, delivery_status, attempts, http_status, last_error
      FROM developer_app_event
     WHERE app_id = ${appId} AND delivery_status <> 'NONE'
     ORDER BY event_id DESC LIMIT 20
  `.execute(db);
  return r.rows.map((e) => ({
    eventId: Number(e.event_id), type: e.event_type, createdAt: e.created_at, status: e.delivery_status,
    attempts: Number(e.attempts), httpStatus: e.http_status, lastError: e.last_error,
  }));
}

export interface CustomerRow {
  grantId: string; status: GrantStatus; customerRef: string | null; playerName: string | null;
  accountName: string | null; accountId: number; permissions: string[]; createdAt: Date;
  lastUsedAt: Date | null; expiresAt: Date | null;
}

export async function selectCustomers(appId: number): Promise<CustomerRow[]> {
  const r = await sql<{
    public_id: string; status: GrantStatus; customer_ref: string | null; player_name: string | null;
    account_name: string | null; account_id: number; permissions: string; created_at: Date;
    last_used_at: Date | null; expires_at: Date | null;
  }>`
    SELECT g.public_id, g.status, g.customer_ref, p.current_name AS player_name, a.display_name AS account_name,
           g.account_id, g.permissions, g.created_at, g.last_used_at, g.expires_at
      FROM developer_app_grant g
      LEFT JOIN economy_players p ON p.player_uuid_bin = g.approver_uuid_bin
      LEFT JOIN accounts a ON a.account_id = g.account_id
     WHERE g.app_id = ${appId}
     ORDER BY g.status IN ('ACTIVE','PENDING') DESC, g.grant_id DESC
     LIMIT 100
  `.execute(db);
  return r.rows.map((g) => ({
    grantId: g.public_id, status: g.status, customerRef: g.customer_ref, playerName: g.player_name,
    accountName: g.account_name, accountId: g.account_id, permissions: splitPermissions(g.permissions),
    createdAt: g.created_at, lastUsedAt: g.last_used_at, expiresAt: g.expires_at,
  }));
}

export interface ActivityRow { activityId: number; at: Date; method: string; route: string; outcome: number; txnId: number | null }

/** The app's newest recorded payments and changes. Addresses are left out. */
export async function selectAppActivity(appId: number): Promise<ActivityRow[]> {
  const r = await sql<{ activity_id: number; at: Date; method: string; route: string; outcome: number; txn_id: number | null }>`
    SELECT activity_id, at, method, route, outcome, txn_id FROM api_activity
     WHERE app_id = ${appId} ORDER BY activity_id DESC LIMIT 20
  `.execute(db);
  return r.rows.map((a) => ({
    activityId: Number(a.activity_id), at: a.at, method: a.method, route: a.route, outcome: Number(a.outcome),
    txnId: a.txn_id === null ? null : Number(a.txn_id),
  }));
}

// ── Customer side ──

export interface FirmChoice { firmId: number; name: string }

/** Active firms the player is the proprietor of. */
export async function selectProprietorFirms(playerUuid: string): Promise<FirmChoice[]> {
  const r = await sql<{ firm_id: number; display_name: string }>`
    SELECT firm_id, display_name FROM firm
     WHERE proprietor_uuid_bin = ${uuidToBin(playerUuid)} AND is_archived = 0
     ORDER BY display_name
  `.execute(db);
  return r.rows.map((f) => ({ firmId: f.firm_id, name: f.display_name }));
}

export interface OwnedAccount {
  accountId: number; type: 'PERSONAL' | 'BUSINESS'; name: string | null; firmId: number | null; firmName: string | null;
}

/**
 * The accounts the player may connect to an app: their own unarchived personal
 * account, and unarchived accounts of active firms they are the proprietor of.
 */
export async function selectOwnedAccounts(playerUuid: string): Promise<OwnedAccount[]> {
  const bin = uuidToBin(playerUuid);
  const r = await sql<{
    account_id: number; account_type: OwnedAccount['type']; display_name: string | null;
    firm_id: number | null; firm_name: string | null;
  }>`
    SELECT a.account_id, a.account_type, a.display_name, NULL AS firm_id, NULL AS firm_name
      FROM accounts a
     WHERE a.owner_uuid_bin = ${bin} AND a.account_type = 'PERSONAL' AND a.is_archived = 0
    UNION ALL
    SELECT a.account_id, a.account_type, a.display_name, f.firm_id, f.display_name
      FROM firm f
      JOIN firm_accounts fa ON fa.firm_id = f.firm_id AND fa.removed_at IS NULL
      JOIN accounts a ON a.account_id = fa.account_id AND a.account_type = 'BUSINESS' AND a.is_archived = 0
     WHERE f.proprietor_uuid_bin = ${bin} AND f.is_archived = 0
     ORDER BY firm_name, account_id
  `.execute(db);
  return r.rows.map((a) => ({
    accountId: a.account_id, type: a.account_type, name: a.display_name, firmId: a.firm_id, firmName: a.firm_name,
  }));
}

export async function selectVerifiedHosts(appId: number): Promise<string[]> {
  return (await selectDomains(appId)).filter((d) => d.verifiedAt !== null).map((d) => d.host);
}

export interface MyGrantRow {
  grantId: string; rowId: number; appPublicId: string; appName: string | null; accountId: number;
  accountName: string | null; firmName: string | null; permissions: string[];
  paymentLimit: string | null; dailyLimit: string | null; spentToday: string;
  status: GrantStatus; createdAt: Date; lastUsedAt: Date | null; expiresAt: Date | null;
  /** The player holds the account now (their own, or a firm's as proprietor). */
  holdsAccount: boolean;
}

/** Grants the player approved, and grants on accounts of firms they are the proprietor of. */
export async function selectGrantsFor(playerUuid: string): Promise<MyGrantRow[]> {
  const bin = uuidToBin(playerUuid);
  const r = await sql<{
    public_id: string; grant_id: number; app_public_id: string; app_name: string | null; account_id: number;
    account_name: string | null; firm_name: string | null; permissions: string; payment_limit: string | null;
    daily_limit: string | null; spent_today: string; status: GrantStatus; created_at: Date;
    last_used_at: Date | null; expires_at: Date | null; holds_account: number;
  }>`
    SELECT g.public_id, g.grant_id, d.public_id AS app_public_id, v.name AS app_name, g.account_id,
           a.display_name AS account_name, f.display_name AS firm_name, g.permissions, g.payment_limit,
           g.daily_limit, IF(g.spent_day = UTC_DATE(), g.spent, 0.00) AS spent_today, g.status, g.created_at,
           g.last_used_at, g.expires_at,
           COALESCE((g.firm_id IS NULL AND a.owner_uuid_bin = ${bin})
             OR (g.firm_id IS NOT NULL AND f.proprietor_uuid_bin = ${bin} AND f.is_archived = 0), 0) AS holds_account
      FROM developer_app_grant g
      JOIN developer_app d ON d.app_id = g.app_id
      LEFT JOIN developer_app_version v ON v.version_id = COALESCE(d.live_version_id,
             (SELECT MAX(x.version_id) FROM developer_app_version x WHERE x.app_id = d.app_id))
      LEFT JOIN accounts a ON a.account_id = g.account_id
      LEFT JOIN firm f ON f.firm_id = g.firm_id
     WHERE g.approver_uuid_bin = ${bin}
        OR g.firm_id IN (SELECT pf.firm_id FROM firm pf WHERE pf.proprietor_uuid_bin = ${bin} AND pf.is_archived = 0)
     ORDER BY g.status IN ('ACTIVE','PENDING') DESC, g.grant_id DESC
     LIMIT 100
  `.execute(db);
  return r.rows.map((g) => ({
    grantId: g.public_id, rowId: Number(g.grant_id), appPublicId: g.app_public_id, appName: g.app_name,
    accountId: g.account_id, accountName: g.account_name, firmName: g.firm_name,
    permissions: splitPermissions(g.permissions), paymentLimit: g.payment_limit, dailyLimit: g.daily_limit,
    spentToday: String(g.spent_today), status: g.status, createdAt: g.created_at, lastUsedAt: g.last_used_at,
    expiresAt: g.expires_at, holdsAccount: !!Number(g.holds_account),
  }));
}

export interface GrantPaymentRow { rowId: number; txnId: number; at: Date; amount: string }

/** The newest recorded payments per grant: what left the grant's account in each. */
export async function selectGrantPayments(rowIds: readonly number[], perGrant = 5): Promise<GrantPaymentRow[]> {
  if (rowIds.length === 0) return [];
  const r = await sql<{ grant_id: number; txn_id: number; at: Date; amount: string }>`
    SELECT grant_id, txn_id, at, amount FROM (
      SELECT aa.grant_id, aa.txn_id, aa.at, -p.amount AS amount,
             ROW_NUMBER() OVER (PARTITION BY aa.grant_id ORDER BY aa.activity_id DESC) AS n
        FROM api_activity aa
        JOIN developer_app_grant g ON g.grant_id = aa.grant_id
        JOIN ledger_postings p ON p.txn_id = aa.txn_id AND p.account_id = g.account_id AND p.amount < 0
       WHERE aa.grant_id IN (${sql.join([...rowIds])})
    ) x
     WHERE n <= ${perGrant}
     ORDER BY grant_id, n
  `.execute(db);
  return r.rows.map((p) => ({ rowId: Number(p.grant_id), txnId: Number(p.txn_id), at: p.at, amount: String(p.amount) }));
}

/** `api_keys.label` came with V79. */
export async function selectKeyLabels(keyIds: readonly number[]): Promise<Map<number, string>> {
  if (keyIds.length === 0) return new Map();
  const r = await sql<{ key_id: number; label: string | null }>`
    SELECT key_id, label FROM api_keys WHERE key_id IN (${sql.join([...keyIds])}) AND label IS NOT NULL
  `.execute(db);
  return new Map(r.rows.map((k) => [Number(k.key_id), k.label!]));
}

export interface ManagedKeyRow {
  keyId: number; type: 'PERSONAL' | 'BUSINESS' | 'GOVERNMENT' | 'SERVICE'; ownerUuid: string;
  firmId: number | null; accountId: number | null; revoked: boolean;
}

export async function selectKey(keyId: number): Promise<ManagedKeyRow | null> {
  const r = await sql<{
    key_id: number; key_type: ManagedKeyRow['type']; owner_uuid_bin: Buffer; firm_id: number | null;
    account_id: number | null; revoked: number;
  }>`
    SELECT key_id, key_type, owner_uuid_bin, firm_id, account_id, revoked FROM api_keys WHERE key_id = ${keyId}
  `.execute(db);
  const k = r.rows[0];
  return k ? {
    keyId: Number(k.key_id), type: k.key_type, ownerUuid: binToUuid(k.owner_uuid_bin), firmId: k.firm_id,
    accountId: k.account_id, revoked: !!Number(k.revoked),
  } : null;
}

/** The customer link behind a token, found by the token's SHA-256. REST uses it up; this only reads. */
export async function selectLink(appId: number, tokenHash: Buffer): Promise<{ customerRef: string; used: boolean; expired: boolean } | null> {
  const r = await sql<{ customer_ref: string; used: number; expired: number }>`
    SELECT customer_ref, used_at IS NOT NULL AS used, expires_at <= CURRENT_TIMESTAMP(3) AS expired
      FROM developer_app_link
     WHERE app_id = ${appId} AND token_hash = ${tokenHash}
  `.execute(db);
  const l = r.rows[0];
  return l ? { customerRef: l.customer_ref, used: !!Number(l.used), expired: !!Number(l.expired) } : null;
}
