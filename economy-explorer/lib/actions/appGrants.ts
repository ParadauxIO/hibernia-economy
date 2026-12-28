'use server';
import { revalidatePath } from 'next/cache';
import { actionError } from '@/lib/actionError';
import { auditMutation } from '@/lib/audit';
import { requireLinkedViewer } from '@/lib/auth/linked';
import { AMOUNT_ERROR, amount } from '@/lib/developerApps/input';
import type { AppActionResult } from '@/lib/developerApps/result';
import { parseMoney } from '@/lib/money';
import { requireMyGrant } from '@/lib/services/developerApps';
import { lowerGrantLimits, revokeAppGrant } from '@/lib/treasuryApps';

const PAGE = '/me/apps';

export async function revokeGrantAction(grantId: string): Promise<AppActionResult> {
  const viewer = await requireLinkedViewer(PAGE);
  const grant = await requireMyGrant(viewer, grantId);
  try {
    await revokeAppGrant(grant.grantId);
    const note = await auditMutation(viewer, {
      action: 'app_grant.revoke', path: PAGE, targetType: 'app_grant', targetId: grant.grantId,
      before: { status: grant.status, accountId: grant.accountId }, after: { status: 'REVOKED' },
    });
    revalidatePath(PAGE);
    return { ok: true, ...(note ? { note } : {}) };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function lowerLimitsAction(grantId: string, paymentLimit: unknown, dailyLimit: unknown): Promise<AppActionResult> {
  const viewer = await requireLinkedViewer(PAGE);
  const grant = await requireMyGrant(viewer, grantId);
  const payment = amount(paymentLimit);
  const daily = amount(dailyLimit);
  if (!payment || !daily) return { ok: false, error: AMOUNT_ERROR };
  if (!grant.paymentLimit || !grant.dailyLimit || (grant.status !== 'ACTIVE' && grant.status !== 'PENDING')) {
    return { ok: false, error: 'This app has no spending limits to change.' };
  }
  if (parseMoney(payment) > parseMoney(grant.paymentLimit) || parseMoney(daily) > parseMoney(grant.dailyLimit)) {
    return { ok: false, error: 'Limits can only be lowered. To raise one, connect the app again.' };
  }
  try {
    await lowerGrantLimits(grant.grantId, payment, daily);
    const note = await auditMutation(viewer, {
      action: 'app_grant.limits', path: PAGE, targetType: 'app_grant', targetId: grant.grantId,
      before: { paymentLimit: grant.paymentLimit, dailyLimit: grant.dailyLimit }, after: { paymentLimit: payment, dailyLimit: daily },
    });
    revalidatePath(PAGE);
    return { ok: true, ...(note ? { note } : {}) };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}
