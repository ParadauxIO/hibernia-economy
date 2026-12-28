'use server';
import { revalidatePath } from 'next/cache';
import { actionError } from '@/lib/actionError';
import { auditMutation } from '@/lib/audit';
import { requireLinkedViewer } from '@/lib/auth/linked';
import type { Viewer } from '@/lib/auth/viewer';
import type { AppActionResult } from '@/lib/developerApps/result';
import { connectAccounts, gatedPlayer, myProprietorFirms, requireMyKey } from '@/lib/services/developerApps';
import { issuePlayerKey, labelPlayerKey, reissuePlayerKey, revokePlayerKey } from '@/lib/treasuryApps';
import { isId } from '@/lib/util/ids';

// A player's own API keys, under the rules of the in-game commands: a personal
// key is managed by its owner, a business key by the firm's current proprietor.

const PAGE = '/me/developer';
const INVALID: AppActionResult = { ok: false, error: 'Invalid request.' };

const labelText = (value: unknown) => typeof value === 'string' && value.trim().length <= 64 ? value.trim() : null;

async function done(viewer: Viewer, keyId: number, action: string, after: unknown, token?: string): Promise<AppActionResult> {
  const note = await auditMutation(viewer, {
    action: `api_key.${action}`, path: PAGE, targetType: 'api_key', targetId: keyId, before: null, after,
  });
  revalidatePath(PAGE);
  return { ok: true, keyId, ...(token ? { token } : {}), ...(note ? { note } : {}) };
}

export interface IssueKeyInput { type: 'PERSONAL' | 'BUSINESS'; firmId?: number; accountId?: number; label: string }

export async function issueKeyAction(input: IssueKeyInput): Promise<AppActionResult> {
  const viewer = await requireLinkedViewer(PAGE);
  await gatedPlayer(viewer);
  const posted: Partial<Record<keyof IssueKeyInput, unknown>> = Object(input);
  const label = labelText(posted.label);
  const { type, firmId, accountId } = posted;
  if (label === null || (type !== 'PERSONAL' && type !== 'BUSINESS')
      || (firmId !== undefined && !isId(firmId)) || (accountId !== undefined && !isId(accountId))) return INVALID;
  try {
    const accounts = await connectAccounts(viewer);
    let target: { firmId?: number; accountId?: number };
    if (type === 'PERSONAL') {
      const personal = accounts.find((a) => a.type === 'PERSONAL');
      if (!personal) return { ok: false, error: 'You have no personal account.' };
      target = { accountId: personal.accountId };
    } else {
      if (firmId === undefined || !(await myProprietorFirms(viewer)).some((f) => f.firmId === firmId)) {
        return { ok: false, error: 'You are not the proprietor of that firm.' };
      }
      if (accountId !== undefined && !accounts.some((a) => a.accountId === accountId && a.firmId === firmId)) {
        return { ok: false, error: 'That account does not belong to the firm.' };
      }
      target = { firmId, ...(accountId !== undefined && { accountId }) };
    }
    const key = await issuePlayerKey({ type, ...target, ...(label && { label }) });
    return await done(viewer, key.keyId, 'issue', { type, ...target, label: label || null }, key.token);
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function reissueKeyAction(keyId: number): Promise<AppActionResult> {
  const viewer = await requireLinkedViewer(PAGE);
  const key = await requireMyKey(viewer, keyId);
  if (key.revoked) return { ok: false, error: 'A revoked key cannot be reissued. Issue a new one.' };
  try {
    const issued = await reissuePlayerKey(key.keyId);
    return await done(viewer, key.keyId, 'reissue', { expiresAt: issued.expiresAt }, issued.token);
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function revokeKeyAction(keyId: number): Promise<AppActionResult> {
  const viewer = await requireLinkedViewer(PAGE);
  const key = await requireMyKey(viewer, keyId);
  try {
    await revokePlayerKey(key.keyId);
    return await done(viewer, key.keyId, 'revoke', { revoked: true });
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function labelKeyAction(keyId: number, label: unknown): Promise<AppActionResult> {
  const viewer = await requireLinkedViewer(PAGE);
  const key = await requireMyKey(viewer, keyId);
  const text = labelText(label);
  if (text === null) return { ok: false, error: 'The name can be at most 64 characters.' };
  try {
    await labelPlayerKey(key.keyId, text);
    return await done(viewer, key.keyId, 'label', { label: text });
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}
