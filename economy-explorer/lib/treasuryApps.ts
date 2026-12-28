import 'server-only';
import { adminApi } from '@/lib/treasury';

/**
 * Server-only client for the developer app and API key routes of
 * treasury-rest-api (see wiki/developer-apps.md, "Explorer to REST"). Explorer
 * reads through lib/sql and sends every write through here. REST checks the gate
 * and ownership again; Explorer checks staff permissions before calling the
 * staff routes. Returned tokens and secrets are shown once and never logged.
 */
const { adminPath, id, publicId, host, call, callVoid, request } = adminApi;

export type AppPermission = 'balance.read' | 'transactions.read' | 'payments.create';

/** The fields of one app version, as staff review it. */
export interface AppVersionFields {
  name: string;
  description: string;
  permissions: AppPermission[];
  permissionReason: string;
  returnUrl: string | null;
  websiteUrl: string | null;
  discordUrl: string | null;
  sourceUrl: string | null;
  supportContact: string;
  discordHandle: string;
  backupContact: string;
  hostingProvider: string;
}

// ── Player routes ──

const app = (appId: unknown) => publicId(appId);

export const createDeveloperApp = async (body: AppVersionFields & { ownerFirmId?: number | null }) =>
  call<{ appId: string }>(adminPath`/api/v1/admin/developer/apps`, 'POST', body);

/** Creates or edits the open draft. */
export const saveAppDraft = async (appId: string, body: AppVersionFields) =>
  callVoid(adminPath`/api/v1/admin/developer/apps/${app(appId)}/draft`, 'PUT', body);

export const submitApp = async (appId: string, termsVersion: number) =>
  callVoid(adminPath`/api/v1/admin/developer/apps/${app(appId)}/submit`, 'POST', { termsVersion });

/** Deletes the app, ending its grants and credentials. */
export const deleteDeveloperApp = async (appId: string) =>
  callVoid(adminPath`/api/v1/admin/developer/apps/${app(appId)}`, 'DELETE');

export const createAppCredential = async (appId: string) =>
  call<{ credentialId: number; token: string }>(adminPath`/api/v1/admin/developer/apps/${app(appId)}/credentials`, 'POST');

export const revokeAppCredential = async (appId: string, credentialId: number) =>
  callVoid(adminPath`/api/v1/admin/developer/apps/${app(appId)}/credentials/${id(credentialId)}`, 'DELETE');

export const addAppAddress = async (appId: string, body: { cidr: string; label?: string | null }) =>
  call<{ addressId: number; cidr: string }>(adminPath`/api/v1/admin/developer/apps/${app(appId)}/addresses`, 'POST', body);

export const removeAppAddress = async (appId: string, addressId: number) =>
  callVoid(adminPath`/api/v1/admin/developer/apps/${app(appId)}/addresses/${id(addressId)}`, 'DELETE');

export const addAppDomain = async (appId: string, domain: string) =>
  call<{ code: string }>(adminPath`/api/v1/admin/developer/apps/${app(appId)}/domains`, 'POST', { host: domain });

export const verifyAppDomain = async (appId: string, domain: string) =>
  call<{ verified: boolean }>(adminPath`/api/v1/admin/developer/apps/${app(appId)}/domains/${host(domain)}/verify`, 'POST');

/** `secret` is present only when this call created the webhook. */
export const setAppWebhook = async (appId: string, body: { targetUrl: string; active: boolean }): Promise<{ secret?: string }> => {
  const res = await request(adminPath`/api/v1/admin/developer/apps/${app(appId)}/webhook`, 'PUT', body);
  const text = await res.text();
  return text ? JSON.parse(text) as { secret?: string } : {};
};

export const rotateAppWebhookSecret = async (appId: string) =>
  call<{ secret: string }>(adminPath`/api/v1/admin/developer/apps/${app(appId)}/webhook/secret`, 'POST');

export const deleteAppWebhook = async (appId: string) =>
  callVoid(adminPath`/api/v1/admin/developer/apps/${app(appId)}/webhook`, 'DELETE');

export const testAppWebhook = async (appId: string) =>
  callVoid(adminPath`/api/v1/admin/developer/apps/${app(appId)}/webhook/test`, 'POST');

export interface ConnectDecision {
  decision: 'approve' | 'decline';
  linkToken?: string;
  accountId: number;
  versionId: number;
  paymentLimit?: string;
  dailyLimit?: string;
  expiresInDays?: number;
}
export interface ConnectResult {
  grantId?: string;
  status: string;
  returnUrl?: string | null;
}

export const decideConnect = async (appId: string, body: ConnectDecision) =>
  call<ConnectResult>(adminPath`/api/v1/admin/developer/connect/${app(appId)}`, 'POST', body);

/** Lower caps only; raising one needs a new grant. */
export const lowerGrantLimits = async (grantId: string, paymentLimit: string, dailyLimit: string) =>
  callVoid(adminPath`/api/v1/admin/developer/grants/${publicId(grantId)}`, 'PATCH', { paymentLimit, dailyLimit });

export const revokeAppGrant = async (grantId: string) =>
  callVoid(adminPath`/api/v1/admin/developer/grants/${publicId(grantId)}/revoke`, 'POST');

export interface IssuedKey {
  keyId: number;
  token: string;
  expiresAt: string;
}

export const issuePlayerKey = async (body: { type: 'PERSONAL' | 'BUSINESS'; firmId?: number; accountId?: number; label?: string }) =>
  call<IssuedKey>(adminPath`/api/v1/admin/developer/keys`, 'POST', body);

export const reissuePlayerKey = async (keyId: number) =>
  call<IssuedKey>(adminPath`/api/v1/admin/developer/keys/${id(keyId)}/reissue`, 'POST');

export const revokePlayerKey = async (keyId: number) =>
  callVoid(adminPath`/api/v1/admin/developer/keys/${id(keyId)}/revoke`, 'POST');

export const labelPlayerKey = async (keyId: number, label: string) =>
  callVoid(adminPath`/api/v1/admin/developer/keys/${id(keyId)}`, 'PATCH', { label });

// ── Staff routes ──

export type ReviewDecision = 'APPROVE' | 'REJECT' | 'REQUEST_CHANGES';

export const decideAppVersion = async (appId: string, versionId: number, body: { decision: ReviewDecision; note?: string }) =>
  callVoid(adminPath`/api/v1/admin/apps/${app(appId)}/versions/${id(versionId)}/decision`, 'POST', body);

export const suspendApp = async (appId: string, reason: string) =>
  callVoid(adminPath`/api/v1/admin/apps/${app(appId)}/suspend`, 'POST', { reason });

export const resumeApp = async (appId: string, reason: string) =>
  callVoid(adminPath`/api/v1/admin/apps/${app(appId)}/resume`, 'POST', { reason });

export const setAddressExemption = async (appId: string, reason: string) =>
  callVoid(adminPath`/api/v1/admin/apps/${app(appId)}/address-exemption`, 'PUT', { reason });

export const clearAddressExemption = async (appId: string, reason: string) =>
  callVoid(adminPath`/api/v1/admin/apps/${app(appId)}/address-exemption`, 'DELETE', { reason });
