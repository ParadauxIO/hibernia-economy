import 'server-only';
import { getViewer } from '@/lib/auth/viewer';

/**
 * Server-only client for the treasury-rest-api **admin** surface (the ledger-
 * authoritative tier). The explorer never moves money or archives accounts
 * directly — it calls these SERVICE-scoped endpoints, which run the faithful
 * disband/rename control flow in one DB transaction. Configured per environment
 * via TREASURY_API_BASE_URL + TREASURY_ADMIN_TOKEN (k8s secret).
 */
const BASE = process.env.TREASURY_API_BASE_URL?.replace(/\/+$/, '');
const TOKEN = process.env.TREASURY_ADMIN_TOKEN;

export interface DisbandedAccount {
  accountId: number;
  sweptAmount: string | null;
  toAccountId: number | null;
  archived: boolean;
}
export interface DisbandResult {
  firmId: number;
  displayName: string;
  archived: boolean;
  accounts: DisbandedAccount[];
}
export interface FirmResult {
  firmId: number;
  displayName: string;
  archived: boolean;
  /**
   * Rename only: the accounts whose label was renamed along with the firm. Present
   * when the request asked for it and the API supports it; an older API ignores the
   * request and leaves this out, which callers must not mistake for "none matched".
   */
  renamedAccountIds?: number[];
}

/**
 * A request the API answered with a non-2xx status. The message is the API's own
 * (its `message`, else its `error` code, else the raw body); `status` and `code`
 * let a caller tell a name collision from an outage. Failing to reach the API at
 * all, or not having it configured, is a plain Error.
 */
export class TreasuryApiError extends Error {
  constructor(message: string, readonly status: number, readonly code: string | null) {
    super(message);
    this.name = 'TreasuryApiError';
  }
}

export function treasuryAdminConfigured(): boolean {
  return !!(BASE && TOKEN);
}

/**
 * Header naming the signed-in player behind an admin call. treasury-rest-api
 * accepts it only alongside the SERVICE token, validates it, records it as the
 * initiator of admin transfers and in its admin request log (PAR-542).
 */
export const ACTING_PLAYER_HEADER = 'X-Acting-Player';

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/**
 * The acting player's UUID for the current request, or null (signed out,
 * unlinked, or outside a request). Every admin call goes through a server
 * action, so the viewer is the person who clicked.
 */
async function actingPlayer(): Promise<string | null> {
  try {
    const viewer = await getViewer();
    const uuid = viewer.anon ? null : viewer.minecraftUuid;
    return uuid && UUID_RE.test(uuid) ? uuid.toLowerCase() : null;
  } catch {
    return null;
  }
}

/** Request headers for an admin call: the service token and, when known, the acting player. */
export async function adminHeaders(): Promise<Record<string, string>> {
  const headers: Record<string, string> = { authorization: `Bearer ${TOKEN}`, 'content-type': 'application/json' };
  const player = await actingPlayer();
  if (player) headers[ACTING_PLAYER_HEADER] = player;
  return headers;
}

/** One admin request. Throws with the API's `message` (or `error`) on a non-2xx. */
async function request(path: string, method: string, body?: unknown, headers: Record<string, string> = {}): Promise<Response> {
  if (!BASE || !TOKEN) {
    throw new Error('Treasury admin API is not configured (TREASURY_API_BASE_URL / TREASURY_ADMIN_TOKEN).');
  }
  const res = await fetch(`${BASE}${path}`, {
    method,
    headers: { ...await adminHeaders(), ...headers },
    ...(body !== undefined && { body: JSON.stringify(body) }),
    cache: 'no-store',
  });
  if (!res.ok) {
    const text = await res.text().catch(() => '');
    // The API returns { "error": "CODE", "message": "..." }; surface the message.
    let message = text;
    let code: string | null = null;
    try {
      const parsed = JSON.parse(text);
      if (parsed && typeof parsed.error === 'string') code = parsed.error;
      if (parsed && typeof parsed.message === 'string') message = parsed.message;
      else if (parsed && typeof parsed.error === 'string') message = parsed.error;
    } catch {
      /* not JSON — keep raw text */
    }
    throw new TreasuryApiError(message || `Treasury API request failed (${res.status}).`, res.status, code);
  }
  return res;
}

async function call<T>(path: string, method: string, body?: unknown, headers?: Record<string, string>): Promise<T> {
  return (await (await request(path, method, body, headers)).json()) as T;
}

/** Like {@link call} but for 204 No Content responses (no body to parse). */
async function callVoid(path: string, method: string, body?: unknown): Promise<void> {
  await request(path, method, body);
}

export interface TransferResult {
  txnId: number;
  fromAccountId: number;
  toAccountId: number;
  amount: string;
  memo: string;
}
export interface AccountResult {
  accountId: number;
  accountType: string;
  displayName: string | null;
  archived: boolean;
  ownerUuid: string | null;
}

/** Disband a firm: sweep balances → archive accounts → soft-delete links → archive firm. */
export const disbandFirm = (firmId: number) =>
  call<DisbandResult>(`/api/v1/admin/firms/${firmId}/disband`, 'POST');

/**
 * Rename a firm (backend applies the in-game name rules + uniqueness).
 * `renameCorporateAccount` also renames the firm's "<name> Corporate Account"
 * label(s); check `renamedAccountIds` on the result, which an older API omits.
 */
export const renameFirm = (firmId: number, newName: string, options?: { renameCorporateAccount?: boolean }) =>
  call<FirmResult>(`/api/v1/admin/firms/${firmId}/rename`, 'POST', {
    newName,
    ...(options?.renameCorporateAccount && { renameCorporateAccount: true }),
  });

/** Update a firm's business details (HQ region, Discord URL). */
export const updateFirmDetails = (firmId: number, body: { discordUrl?: string | null; hqRegion?: string | null }) =>
  call<FirmResult>(`/api/v1/admin/firms/${firmId}`, 'PATCH', body);

/** Move money between two arbitrary accounts with a memo. */
export const adminTransfer = (body: { fromAccountId: number; toAccountId: number; amount: string; memo: string }, idempotencyKey: string) =>
  call<TransferResult>(`/api/v1/admin/transfers`, 'POST', body, { 'Idempotency-Key': idempotencyKey });

/** Rename any account. */
export const renameAccount = (accountId: number, displayName: string) =>
  call<AccountResult>(`/api/v1/admin/accounts/${accountId}/display-name`, 'PATCH', { displayName });

/** Change an account's owner (UUID or player name). */
export const changeAccountOwner = (accountId: number, owner: string) =>
  call<AccountResult>(`/api/v1/admin/accounts/${accountId}/owner`, 'PATCH', { owner });

/** Archive / unarchive an account. */
export const archiveAccount = (accountId: number) =>
  call<AccountResult>(`/api/v1/admin/accounts/${accountId}/archive`, 'POST');
export const unarchiveAccount = (accountId: number) =>
  call<AccountResult>(`/api/v1/admin/accounts/${accountId}/unarchive`, 'POST');

/** Set a per-issuer rate-limit multiplier override (admin). */
export const setRateLimitOverride = (ownerUuid: string, multiplier: string, note: string | null) =>
  callVoid(`/api/v1/admin/rate-limit-overrides/${encodeURIComponent(ownerUuid)}`, 'PUT', { multiplier, note });

/** Clear a per-issuer rate-limit multiplier override (admin). */
export const clearRateLimitOverride = (ownerUuid: string) =>
  callVoid(`/api/v1/admin/rate-limit-overrides/${encodeURIComponent(ownerUuid)}`, 'DELETE');

export interface AccountRedirectValue {
  playerUuid: string;
  accountId: number;
  note: string | null;
}
/** A redirect before and after one change: no `previous` on a create, no `current` on a removal. */
export interface AccountRedirectChange {
  previous: AccountRedirectValue | null;
  current: AccountRedirectValue | null;
}

/**
 * Create a player's Vault redirect (`expectedAccountId` null), or change the one
 * that still points at `expectedAccountId`. The API refuses when the stored
 * redirect differs from what the caller expected.
 */
export const setAccountRedirect = (playerUuid: string, body: { accountId: number; note: string | null; expectedAccountId: number | null }) =>
  call<AccountRedirectChange>(`/api/v1/admin/account-redirects/${encodeURIComponent(playerUuid)}`, 'PUT', body);

export interface RetiredPlayerName {
  playerUuid: string;
  accountId: number;
  /** The name that was taken away from the player. */
  retiredName: string;
}

/**
 * Give a linked player no name, so only the government account holds it. The API
 * refuses unless the redirect still points at `expectedAccountId` and the player
 * still holds `expectedName`, which must also be that account's name.
 */
export const retirePlayerName = (playerUuid: string, body: { expectedAccountId: number; expectedName: string }) =>
  call<RetiredPlayerName>(`/api/v1/admin/account-redirects/${encodeURIComponent(playerUuid)}/retire-player-name`, 'POST', body);

/** Remove a player's Vault redirect, provided it still points at `expectedAccountId`. */
export const deleteAccountRedirect = (playerUuid: string, expectedAccountId: number) =>
  call<AccountRedirectChange>(`/api/v1/admin/account-redirects/${encodeURIComponent(playerUuid)}?expectedAccountId=${expectedAccountId}`, 'DELETE');

/** Revoke an API key (admin). */
export const revokeApiKey = (keyId: number) =>
  callVoid(`/api/v1/admin/api-keys/${keyId}/revoke`, 'POST');

/** Force-rotate an API key (admin) — invalidates the current token; owner reissues in-game. */
export const rotateApiKey = (keyId: number) =>
  call<{ expiresAt: string }>(`/api/v1/admin/api-keys/${keyId}/rotate`, 'POST');

// ── Webhook subscriptions (ADT-14). The optional ownerUuid scopes a mutation to
//    that owner's row (player self-service) vs. by-id (fleet admin). ──
// encodeURIComponent the interpolated identifier so a non-canonical value can't
// break or alter the request URL (ADT owneruuid-query-not-encoded / owneruuid-url-injection).
const ownerQ = (ownerUuid?: string) => (ownerUuid ? `?ownerUuid=${encodeURIComponent(ownerUuid)}` : '');

export const createWebhook = (body: {
  ownerUuid: string;
  keyType: 'PERSONAL' | 'BUSINESS' | 'GOVERNMENT';
  accountId: number | null;
  firmId: number | null;
  targetUrl: string;
  secret: string;
}) => call<{ subscriptionId: number }>(`/api/v1/admin/webhooks`, 'POST', body);

export const setWebhookActive = (id: number, active: boolean, ownerUuid?: string) =>
  call<{ affected: number }>(`/api/v1/admin/webhooks/${id}/active${ownerQ(ownerUuid)}`, 'PATCH', { active });

export const setWebhookUrl = (id: number, targetUrl: string, ownerUuid?: string) =>
  call<{ affected: number }>(`/api/v1/admin/webhooks/${id}/url${ownerQ(ownerUuid)}`, 'PATCH', { targetUrl });

export const setWebhookSecret = (id: number, secret: string, ownerUuid?: string) =>
  call<{ affected: number }>(`/api/v1/admin/webhooks/${id}/secret${ownerQ(ownerUuid)}`, 'PATCH', { secret });

export const deleteWebhook = (id: number, ownerUuid?: string) =>
  call<{ affected: number }>(`/api/v1/admin/webhooks/${id}${ownerQ(ownerUuid)}`, 'DELETE');

export interface FirmOperationResult {
  firmId: number; proprietorUuid: string; nameReleased: boolean; taxExempt: boolean; accountIds: number[];
}
export const changeFirmProprietor = (id: number, owner: string) =>
  call<FirmOperationResult>(`/api/v1/admin/firms/${id}/proprietor`, 'PATCH', { owner });
export const releaseFirmName = (id: number) =>
  call<FirmOperationResult>(`/api/v1/admin/firms/${id}/release-name`, 'POST');
export const setFirmTaxExempt = (id: number, exempt: boolean) =>
  call<FirmOperationResult>(`/api/v1/admin/firms/${id}/tax-exemption`, 'PATCH', { exempt });
export const syncFirmAccounts = (id: number) =>
  call<FirmOperationResult>(`/api/v1/admin/firms/${id}/sync-accounts`, 'POST');

export const interveneDebit = (id: string, expected: string, next: string, reason: string) =>
  callVoid(`/api/v1/admin/direct-debits/${id}`, 'POST', { expected, next, reason });

export const setKeyLimits = (id: string, revision: number, payment: string, daily: string, reason: string) =>
  callVoid(`/api/v1/admin/api-keys/${id}/limits`, 'POST', { revision, payment, daily, reason });

export const decideDebit = (id: string, approve: boolean) =>
  callVoid(`/api/v1/admin/direct-debits/${id}/decision?approve=${approve}`, 'POST');


export type RoleEdit = {
  operation: 'SAVE' | 'DELETE' | 'CREATE';
  name: string;
  newName: string | null;
  rank: number;
  actions: string[];
  revision: number;
};

export const editFirmRole = (id: number, edit: RoleEdit) =>
  call<FirmOperationResult>(`/api/v1/admin/firms/${id}/access`, 'POST', edit);
