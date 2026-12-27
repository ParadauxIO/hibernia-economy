'use server';
import { revalidatePath } from 'next/cache';
import { randomBytes } from 'node:crypto';
import type { Viewer } from '@/lib/auth/viewer';
import { requireLinkedViewer } from '@/lib/auth/linked';
import { ForbiddenError } from '@/lib/errors';
import { requirePermission } from '@/lib/auth/access';
import { auditMutation, auditView } from '@/lib/audit';
import { readAfter } from '@/lib/auditAfter';
import { findAdminWebhook } from '@/lib/sql/admin';
import type { AdminWebhookRow } from '@/lib/sql/webhook';
import { assertPublicHttpsUrl } from '@/lib/util/ssrf';
import { findAccountsForPlayer } from '@/lib/sql/me';
import { hasFirmAction } from '@/lib/sql/firmAccess';
import { findAccount } from '@/lib/sql/ledger';
import { isId } from '@/lib/util/ids';
import {
  createWebhook,
  setWebhookActive,
  setWebhookUrl,
  setWebhookSecret,
  deleteWebhook,
} from '@/lib/treasury';
import { actionError } from '@/lib/actionError';

export type WebhookActionResult = { ok: boolean; error?: string; secret?: string; /** Set when the change was made but its audit row could not be written. */ note?: string };

// An action receives whatever its caller posts: the id is checked before it is used.
const INVALID: WebhookActionResult = { ok: false, error: 'Invalid request.' };

/** The signing secret is returned once on create/rotate; the caller shows it then discards it. */
function newSecret(): string {
  return randomBytes(32).toString('hex');
}

/** Asserts a signed-in, account-linked viewer and returns their Minecraft UUID. */
function requireLinkedUuid(viewer: Viewer): string {
  requirePermission(viewer, 'webhooks.manage');
  if (!viewer.linked || !viewer.minecraftUuid) {
    throw new ForbiddenError('Sign in and link your Minecraft account to manage webhooks.');
  }
  return viewer.minecraftUuid;
}

/**
 * Create a webhook scoped to the player's own personal account or a firm they
 * have webhook.manage access to. Scope is re-derived/authorised server-side —
 * never trust a client-supplied account id.
 */
export async function createWebhookAction(args: {
  scope: 'account' | 'firm';
  firmId?: number;
  url: string;
}): Promise<WebhookActionResult> {
  const viewer = await requireLinkedViewer();
  const uuid = requireLinkedUuid(viewer);
  try {
    await assertPublicHttpsUrl(args.url);
    const url = args.url.trim();

    let keyType: 'PERSONAL' | 'BUSINESS';
    let accountId: number | null = null;
    let firmId: number | null = null;
    let targetType: 'account' | 'firm';
    let targetId: string;

    if (args.scope === 'firm') {
      const fid = args.firmId;
      if (!isId(fid) || !(await hasFirmAction(fid, uuid, 'webhook.manage'))) {
        throw new ForbiddenError('You do not have webhook access to that firm.');
      }
      keyType = 'BUSINESS';
      firmId = fid;
      targetType = 'firm';
      targetId = `firm:${fid}`;
    } else {
      const personal = (await findAccountsForPlayer(uuid)).find(
        (a) => a.account_type === 'PERSONAL' && a.owner_uuid === uuid,
      );
      if (!personal) return { ok: false, error: 'You have no personal account.' };
      keyType = 'PERSONAL';
      accountId = personal.account_id;
      targetType = 'account';
      targetId = `account:${personal.account_id}`;
    }

    const secret = newSecret();
    // ADT-14: write via the REST admin API; kysely stays read-only.
    await createWebhook({ ownerUuid: uuid, keyType, accountId, firmId, targetUrl: url, secret });
    await auditView(viewer, { method: 'POST', path: '/me/developer/webhooks/create', targetType, targetId, action: 'webhook.create' });
    revalidatePath('/me/developer/webhooks');
    return { ok: true, secret };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function setWebhookActiveAction(id: number, active: boolean): Promise<WebhookActionResult> {
  const viewer = await requireLinkedViewer();
  const uuid = requireLinkedUuid(viewer);
  if (!isId(id) || typeof active !== 'boolean') return INVALID;
  try {
    const { affected: n } = await setWebhookActive(id, active, { ownerUuid: uuid });
    if (n === 0) return { ok: false, error: 'Webhook not found.' };
    await auditView(viewer, { method: 'POST', path: '/me/developer/webhooks/active', targetType: 'webhook', targetId: String(id), action: 'webhook.active' });
    revalidatePath('/me/developer/webhooks');
    revalidatePath(`/me/developer/webhooks/${id}`);
    return { ok: true };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function setWebhookUrlAction(id: number, url: string): Promise<WebhookActionResult> {
  const viewer = await requireLinkedViewer();
  const uuid = requireLinkedUuid(viewer);
  if (!isId(id) || typeof url !== 'string') return INVALID;
  try {
    await assertPublicHttpsUrl(url);
    const { affected: n } = await setWebhookUrl(id, url.trim(), { ownerUuid: uuid });
    if (n === 0) return { ok: false, error: 'Webhook not found.' };
    await auditView(viewer, { method: 'POST', path: '/me/developer/webhooks/url', targetType: 'webhook', targetId: String(id), action: 'webhook.url' });
    revalidatePath('/me/developer/webhooks');
    revalidatePath(`/me/developer/webhooks/${id}`);
    return { ok: true };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function rotateWebhookSecretAction(id: number): Promise<WebhookActionResult> {
  const viewer = await requireLinkedViewer();
  const uuid = requireLinkedUuid(viewer);
  if (!isId(id)) return INVALID;
  try {
    const secret = newSecret();
    const { affected: n } = await setWebhookSecret(id, secret, { ownerUuid: uuid });
    if (n === 0) return { ok: false, error: 'Webhook not found.' };
    await auditView(viewer, { method: 'POST', path: '/me/developer/webhooks/rotate', targetType: 'webhook', targetId: String(id), action: 'webhook.secret.rotate' });
    revalidatePath(`/me/developer/webhooks/${id}`);
    return { ok: true, secret };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function deleteWebhookAction(id: number): Promise<WebhookActionResult> {
  const viewer = await requireLinkedViewer();
  const uuid = requireLinkedUuid(viewer);
  if (!isId(id)) return INVALID;
  try {
    const { affected: n } = await deleteWebhook(id, { ownerUuid: uuid });
    if (n === 0) return { ok: false, error: 'Webhook not found.' };
    await auditView(viewer, { method: 'POST', path: '/me/developer/webhooks/delete', targetType: 'webhook', targetId: String(id), action: 'webhook.delete' });
    revalidatePath('/me/developer/webhooks');
    return { ok: true };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

// ── Admin (fleet-wide management, not owner-scoped) ──────────────────────────

/** A webhook as recorded before and after an admin change. Never includes the signing secret. */
function webhookSnapshot(h: AdminWebhookRow | null) {
  return h && { url: h.url, active: h.active, disabled: h.disabledAt !== null, ownerUuid: h.ownerUuid, accountId: h.accountId, firmId: h.firmId };
}

/** webhook_subscription.key_type is enum(PERSONAL,BUSINESS,GOVERNMENT); SYSTEM/unknown
 *  fall back to PERSONAL since the dispatcher matches by account_id, not key_type. */
function keyTypeForAccount(accountType: string): 'PERSONAL' | 'BUSINESS' | 'GOVERNMENT' {
  if (accountType === 'BUSINESS') return 'BUSINESS';
  if (accountType === 'GOVERNMENT') return 'GOVERNMENT';
  return 'PERSONAL';
}

/**
 * Admin: register an account-scoped webhook for an arbitrary account. Attributed
 * to the account's own owner (so it's model-consistent and the owner sees it in
 * /me/developer/webhooks too); falls back to the admin if the account has no owner.
 */
export async function adminCreateWebhookAction(args: { accountId: number; url: string }): Promise<WebhookActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'webhooks.create.all');
  if (!isId(args.accountId) || typeof args.url !== 'string') return INVALID;
  try {
    await assertPublicHttpsUrl(args.url);
    const account = await findAccount(args.accountId);
    if (!account) return { ok: false, error: `Account #${args.accountId} not found.` };
    const ownerUuid = account.owner_uuid ?? viewer.minecraftUuid;
    if (!ownerUuid) return { ok: false, error: 'Account has no owner and you are not linked; cannot attribute the webhook.' };

    const secret = newSecret();
    await createWebhook({
      ownerUuid,
      keyType: keyTypeForAccount(account.account_type),
      accountId: args.accountId,
      firmId: null,
      targetUrl: args.url.trim(),
      secret,
    });
    const note = await auditMutation(viewer, {
      action: 'webhook.create', path: '/admin/webhooks/create', targetType: 'account', targetId: args.accountId,
      before: null, after: { accountId: args.accountId, ownerUuid, url: args.url.trim(), active: true },
    });
    revalidatePath('/admin/webhooks');
    return { ok: true, secret, ...(note ? { note } : {}) };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function adminSetWebhookActiveAction(id: number, active: boolean): Promise<WebhookActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'webhooks.update.all');
  if (!isId(id) || typeof active !== 'boolean') return INVALID;
  try {
    const before = webhookSnapshot(await findAdminWebhook(id));
    const { affected: n } = await setWebhookActive(id, active, 'any-owner');
    if (n === 0) return { ok: false, error: 'Webhook not found.' };
    const note = await auditMutation(viewer, {
      action: 'webhook.active', path: '/admin/webhooks/active', targetType: 'webhook', targetId: id,
      before, after: await readAfter(async () => webhookSnapshot(await findAdminWebhook(id))),
    });
    revalidatePath('/admin/webhooks');
    return { ok: true, ...(note ? { note } : {}) };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function adminDeleteWebhookAction(id: number): Promise<WebhookActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'webhooks.delete.all');
  if (!isId(id)) return INVALID;
  try {
    const before = webhookSnapshot(await findAdminWebhook(id));
    const { affected: n } = await deleteWebhook(id, 'any-owner');
    if (n === 0) return { ok: false, error: 'Webhook not found.' };
    const note = await auditMutation(viewer, { action: 'webhook.delete', path: '/admin/webhooks/delete', targetType: 'webhook', targetId: id, before, after: null });
    revalidatePath('/admin/webhooks');
    return { ok: true, ...(note ? { note } : {}) };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function adminSetWebhookUrlAction(id: number, url: string): Promise<WebhookActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'webhooks.update.all');
  if (!isId(id) || typeof url !== 'string') return INVALID;
  try {
    await assertPublicHttpsUrl(url);
    const before = webhookSnapshot(await findAdminWebhook(id));
    const { affected } = await setWebhookUrl(id, url.trim(), 'any-owner');
    if (!affected) return { ok: false, error: 'Webhook not found.' };
    const note = await auditMutation(viewer, {
      action: 'webhook.url', path: `/admin/webhooks/${id}`, targetType: 'webhook', targetId: id,
      before, after: await readAfter(async () => webhookSnapshot(await findAdminWebhook(id))),
    });
    revalidatePath('/admin/webhooks');
    revalidatePath(`/admin/webhooks/${id}`);
    return { ok: true, ...(note ? { note } : {}) };
  } catch (e) { return { ok: false, error: actionError(e) }; }
}

export async function adminRotateWebhookSecretAction(id: number): Promise<WebhookActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'webhooks.update.all');
  if (!isId(id)) return INVALID;
  try {
    const secret = newSecret();
    const { affected } = await setWebhookSecret(id, secret, 'any-owner');
    if (!affected) return { ok: false, error: 'Webhook not found.' };
    const note = await auditMutation(viewer, {
      action: 'webhook.secret.rotate', path: `/admin/webhooks/${id}`, targetType: 'webhook', targetId: id,
      before: { secret: '[redacted]' }, after: { secret: '[rotated]' },
    });
    revalidatePath(`/admin/webhooks/${id}`);
    return { ok: true, secret, ...(note ? { note } : {}) };
  } catch (e) { return { ok: false, error: actionError(e) }; }
}
