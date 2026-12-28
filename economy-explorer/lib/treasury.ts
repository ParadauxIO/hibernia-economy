import 'server-only';
import { headers } from 'next/headers';
import { getViewer } from '@/lib/auth/viewer';
import { isDecimalId, isId, isUuid } from '@/lib/util/ids';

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

/**
 * Header carrying the acting player's address, as the trusted gateway reported it
 * to Explorer. treasury-rest-api accepts it only with a SERVICE key.
 */
export const ACTING_PLAYER_ADDRESS_HEADER = 'X-Acting-Player-Address';

/** The caller's address from the one header the gateway overwrites, or null. */
async function actingAddress(): Promise<string | null> {
  try {
    return (await headers()).get('x-envoy-external-address')?.trim() || null;
  } catch {
    return null; // outside a request
  }
}

/**
 * The acting player's UUID for the current request, or null (signed out,
 * unlinked, or outside a request). Every admin call goes through a server
 * action, so the viewer is the person who clicked.
 */
async function actingPlayer(): Promise<string | null> {
  try {
    const viewer = await getViewer();
    const player = viewer.anon ? null : viewer.minecraftUuid;
    return isUuid(player) ? player.toLowerCase() : null;
  } catch {
    return null;
  }
}

/** Request headers for an admin call: the service token and, when known, the acting player. */
export async function adminHeaders(): Promise<Record<string, string>> {
  const result: Record<string, string> = { authorization: `Bearer ${TOKEN}`, 'content-type': 'application/json' };
  const player = await actingPlayer();
  if (player) result[ACTING_PLAYER_HEADER] = player;
  const address = await actingAddress();
  if (address) result[ACTING_PLAYER_ADDRESS_HEADER] = address;
  return result;
}

// ── Admin URLs ───────────────────────────────────────────────────────────────
// Every admin request carries the service token, so treasury-rest-api trusts
// whichever endpoint the URL names. `fetch` resolves `..` and drops everything
// after `#` before it sends a request, so a value placed in a URL unchecked
// could name a different endpoint. request() therefore takes only an AdminPath,
// adminPath`` interpolates only a Segment, and only the checks below make one.
// The checks take `unknown`: a server action hands on whatever its caller posted,
// so the type a client function declares for an id proves nothing at run time.

class Segment {
  constructor(readonly text: string) {}
}
type AdminPath = string & { readonly __adminPath: true };

function adminPath(literals: TemplateStringsArray, ...segments: Segment[]): AdminPath {
  let path = literals[0] ?? '';
  segments.forEach((segment, i) => {
    if (!(segment instanceof Segment)) throw new Error('Invalid request.');
    path += segment.text + (literals[i + 1] ?? '');
  });
  return path as AdminPath;
}

/** A numeric row id. Refuses anything except a positive integer held as a number. */
function id(value: unknown): Segment {
  if (!isId(value)) throw new Error('Invalid id.');
  return new Segment(String(value));
}

/** A row id carried as decimal text (a BIGINT a double may not hold exactly). */
function decimalId(value: unknown): Segment {
  if (!isDecimalId(value)) throw new Error('Invalid id.');
  return new Segment(value);
}

/** A player UUID, lower-cased. */
function uuid(value: unknown): Segment {
  if (!isUuid(value)) throw new Error('Invalid player.');
  return new Segment(value.toLowerCase());
}

function flag(value: unknown): Segment {
  if (typeof value !== 'boolean') throw new Error('Invalid request.');
  return new Segment(String(value));
}

/** A DNS name of at least two labels: nothing that could change the URL's meaning. */
const HOST = /^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z0-9-]{2,63}$/;

function host(value: unknown): Segment {
  if (typeof value !== 'string' || !HOST.test(value)) throw new Error('Invalid host.');
  return new Segment(value);
}

/** A UUID that names something other than a player (an app, a grant). */
function publicId(value: unknown): Segment {
  if (!isUuid(value)) throw new Error('Invalid id.');
  return new Segment(value.toLowerCase());
}

/** How long one admin request may take before it is given up. */
const REQUEST_TIMEOUT_MS = 15_000;

/** Longer limit for calls that lock rows and work through several accounts in one transaction. */
const LONG_REQUEST_TIMEOUT_MS = 60_000;

/** Runs a request or the read of its body, saying so when the time limit passes. */
async function guardTimeout<T>(method: string, run: () => Promise<T>): Promise<T> {
  try {
    return await run();
  } catch (error) {
    if (error instanceof Error && (error.name === 'TimeoutError' || error.name === 'AbortError')) {
      throw new Error(method === 'GET'
        ? 'The Treasury API did not answer in time. Try again.'
        : 'The Treasury API did not answer in time. The change may have been applied: check before retrying.');
    }
    throw error;
  }
}

/** One admin request. Throws with the API's `message` (or `error`) on a non-2xx. */
async function request(path: AdminPath, method: string, body?: unknown, headers: Record<string, string> = {}, timeoutMs = REQUEST_TIMEOUT_MS): Promise<Response> {
  if (!BASE || !TOKEN) {
    throw new Error('Treasury admin API is not configured (TREASURY_API_BASE_URL / TREASURY_ADMIN_TOKEN).');
  }
  const res = await guardTimeout(method, async () => fetch(`${BASE}${path}`, {
    method,
    headers: { ...await adminHeaders(), ...headers },
    ...(body !== undefined && { body: JSON.stringify(body) }),
    cache: 'no-store',
    signal: AbortSignal.timeout(timeoutMs),
  }));
  if (!res.ok) {
    const text = await res.text().catch(() => '');
    // The API answers a request it refused with { "error": "CODE", "message": "..." },
    // whatever the status; that message is written for people. A body without that
    // shape (a proxy page, a Tomcat error page) is not, so only the status goes on.
    const json = (res.headers.get('content-type') ?? '').toLowerCase().includes('json');
    let message = `Treasury API request failed (${res.status}).`;
    let code: string | null = null;
    if (json) {
      try {
        const parsed = JSON.parse(text);
        if (parsed && typeof parsed.error === 'string' && typeof parsed.message === 'string') {
          code = parsed.error;
          if (parsed.message) message = parsed.message;
        } else if (parsed && typeof parsed.error === 'string' && res.status < 500) {
          code = parsed.error;
          message = parsed.error || message;
        }
      } catch {
        /* not JSON after all */
      }
    }
    throw new TreasuryApiError(message, res.status, code);
  }
  return res;
}

async function call<T>(path: AdminPath, method: string, body?: unknown, headers?: Record<string, string>, timeoutMs?: number): Promise<T> {
  return guardTimeout(method, async () => (await (await request(path, method, body, headers, timeoutMs)).json()) as T);
}

/** Like {@link call} but for 204 No Content responses (no body to parse). */
async function callVoid(path: AdminPath, method: string, body?: unknown): Promise<void> {
  await request(path, method, body);
}

/**
 * The request and path helpers, for other server-only admin clients
 * (lib/treasuryApps.ts). Every URL still has to be built with `adminPath`.
 */
export const adminApi = { adminPath, id, publicId, host, call, callVoid, request } as const;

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
export const disbandFirm = async (firmId: number) =>
  call<DisbandResult>(adminPath`/api/v1/admin/firms/${id(firmId)}/disband`, 'POST', undefined, undefined, LONG_REQUEST_TIMEOUT_MS);

/**
 * Rename a firm (backend applies the in-game name rules + uniqueness).
 * `renameCorporateAccount` also renames the firm's "<name> Corporate Account"
 * label(s); check `renamedAccountIds` on the result, which an older API omits.
 */
export const renameFirm = async (firmId: number, newName: string, options?: { renameCorporateAccount?: boolean }) =>
  call<FirmResult>(adminPath`/api/v1/admin/firms/${id(firmId)}/rename`, 'POST', {
    newName,
    ...(options?.renameCorporateAccount && { renameCorporateAccount: true }),
  });

/** Update a firm's business details (HQ region, Discord URL). */
export const updateFirmDetails = async (firmId: number, body: { discordUrl?: string | null; hqRegion?: string | null }) =>
  call<FirmResult>(adminPath`/api/v1/admin/firms/${id(firmId)}`, 'PATCH', body);

/** Move money between two arbitrary accounts with a memo. */
export const adminTransfer = async (body: { fromAccountId: number; toAccountId: number; amount: string; memo: string }, idempotencyKey: string) =>
  call<TransferResult>(adminPath`/api/v1/admin/transfers`, 'POST', body, { 'Idempotency-Key': idempotencyKey });

/** Rename any account. */
export const renameAccount = async (accountId: number, displayName: string) =>
  call<AccountResult>(adminPath`/api/v1/admin/accounts/${id(accountId)}/display-name`, 'PATCH', { displayName });

/** Change an account's owner (UUID or player name). */
export const changeAccountOwner = async (accountId: number, owner: string) =>
  call<AccountResult>(adminPath`/api/v1/admin/accounts/${id(accountId)}/owner`, 'PATCH', { owner });

/** Archive / unarchive an account. */
export const archiveAccount = async (accountId: number) =>
  call<AccountResult>(adminPath`/api/v1/admin/accounts/${id(accountId)}/archive`, 'POST');
export const unarchiveAccount = async (accountId: number) =>
  call<AccountResult>(adminPath`/api/v1/admin/accounts/${id(accountId)}/unarchive`, 'POST');

/** Set a per-issuer rate-limit multiplier override (admin). */
export const setRateLimitOverride = async (ownerUuid: string, multiplier: string, note: string | null) =>
  callVoid(adminPath`/api/v1/admin/rate-limit-overrides/${uuid(ownerUuid)}`, 'PUT', { multiplier, note });

/** Clear a per-issuer rate-limit multiplier override (admin). */
export const clearRateLimitOverride = async (ownerUuid: string) =>
  callVoid(adminPath`/api/v1/admin/rate-limit-overrides/${uuid(ownerUuid)}`, 'DELETE');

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
export const setAccountRedirect = async (playerUuid: string, body: { accountId: number; note: string | null; expectedAccountId: number | null }) =>
  call<AccountRedirectChange>(adminPath`/api/v1/admin/account-redirects/${uuid(playerUuid)}`, 'PUT', body);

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
export const retirePlayerName = async (playerUuid: string, body: { expectedAccountId: number; expectedName: string }) =>
  call<RetiredPlayerName>(adminPath`/api/v1/admin/account-redirects/${uuid(playerUuid)}/retire-player-name`, 'POST', body);

/** Remove a player's Vault redirect, provided it still points at `expectedAccountId`. */
export const deleteAccountRedirect = async (playerUuid: string, expectedAccountId: number) =>
  call<AccountRedirectChange>(adminPath`/api/v1/admin/account-redirects/${uuid(playerUuid)}?expectedAccountId=${id(expectedAccountId)}`, 'DELETE');

/** Revoke an API key (admin). */
export const revokeApiKey = async (keyId: number) =>
  callVoid(adminPath`/api/v1/admin/api-keys/${id(keyId)}/revoke`, 'POST');

/** Force-rotate an API key (admin) — invalidates the current token; owner reissues in-game. */
export const rotateApiKey = async (keyId: number) =>
  call<{ expiresAt: string }>(adminPath`/api/v1/admin/api-keys/${id(keyId)}/rotate`, 'POST');

// ── Webhook subscriptions (ADT-14) ──

/**
 * Whose subscription a change may touch. A player managing their own webhooks
 * names themselves, and the API then changes the subscription only if it is
 * theirs. Fleet administration says `'any-owner'`. The choice is always spelled
 * out, so a missing owner can never widen a player's call to every subscription.
 */
export type WebhookScope = { ownerUuid: string } | 'any-owner';

function ownerScope(scope: unknown): Segment {
  if (scope === 'any-owner') return new Segment('anyOwner=true');
  const owner = typeof scope === 'object' && scope !== null && 'ownerUuid' in scope ? scope.ownerUuid : undefined;
  return new Segment(`ownerUuid=${uuid(owner).text}`);
}

export const createWebhook = async (body: {
  ownerUuid: string;
  keyType: 'PERSONAL' | 'BUSINESS' | 'GOVERNMENT';
  accountId: number | null;
  firmId: number | null;
  targetUrl: string;
  secret: string;
}) => call<{ subscriptionId: number }>(adminPath`/api/v1/admin/webhooks`, 'POST', body);

export const setWebhookActive = async (webhookId: number, active: boolean, scope: WebhookScope) =>
  call<{ affected: number }>(adminPath`/api/v1/admin/webhooks/${id(webhookId)}/active?${ownerScope(scope)}`, 'PATCH', { active });

export const setWebhookUrl = async (webhookId: number, targetUrl: string, scope: WebhookScope) =>
  call<{ affected: number }>(adminPath`/api/v1/admin/webhooks/${id(webhookId)}/url?${ownerScope(scope)}`, 'PATCH', { targetUrl });

export const setWebhookSecret = async (webhookId: number, secret: string, scope: WebhookScope) =>
  call<{ affected: number }>(adminPath`/api/v1/admin/webhooks/${id(webhookId)}/secret?${ownerScope(scope)}`, 'PATCH', { secret });

export const deleteWebhook = async (webhookId: number, scope: WebhookScope) =>
  call<{ affected: number }>(adminPath`/api/v1/admin/webhooks/${id(webhookId)}?${ownerScope(scope)}`, 'DELETE');

export interface FirmOperationResult {
  firmId: number; proprietorUuid: string; nameReleased: boolean; taxExempt: boolean; accountIds: number[];
}
export const changeFirmProprietor = async (firmId: number, owner: string) =>
  call<FirmOperationResult>(adminPath`/api/v1/admin/firms/${id(firmId)}/proprietor`, 'PATCH', { owner });
export const releaseFirmName = async (firmId: number) =>
  call<FirmOperationResult>(adminPath`/api/v1/admin/firms/${id(firmId)}/release-name`, 'POST');
export const setFirmTaxExempt = async (firmId: number, exempt: boolean) =>
  call<FirmOperationResult>(adminPath`/api/v1/admin/firms/${id(firmId)}/tax-exemption`, 'PATCH', { exempt });
export const syncFirmAccounts = async (firmId: number) =>
  call<FirmOperationResult>(adminPath`/api/v1/admin/firms/${id(firmId)}/sync-accounts`, 'POST', undefined, undefined, LONG_REQUEST_TIMEOUT_MS);

export const interveneDebit = async (mandateId: string, expected: string, next: string, reason: string) =>
  callVoid(adminPath`/api/v1/admin/direct-debits/${decimalId(mandateId)}`, 'POST', { expected, next, reason });

export const setKeyLimits = async (keyId: string, revision: number, payment: string, daily: string, reason: string) =>
  callVoid(adminPath`/api/v1/admin/api-keys/${decimalId(keyId)}/limits`, 'POST', { revision, payment, daily, reason });

export const decideDebit = async (mandateId: string, approve: boolean) =>
  callVoid(adminPath`/api/v1/admin/direct-debits/${decimalId(mandateId)}/decision?approve=${flag(approve)}`, 'POST');

export type RoleEdit = {
  operation: 'SAVE' | 'DELETE' | 'CREATE';
  name: string;
  newName: string | null;
  rank: number;
  actions: string[];
  revision: number;
};

export const editFirmRole = async (firmId: number, edit: RoleEdit) =>
  call<FirmOperationResult>(adminPath`/api/v1/admin/firms/${id(firmId)}/access`, 'POST', edit);
