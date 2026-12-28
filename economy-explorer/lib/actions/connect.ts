'use server';
import { cookies } from 'next/headers';
import { actionError } from '@/lib/actionError';
import { auditMutation } from '@/lib/audit';
import { requireLinkedViewer } from '@/lib/auth/linked';
import { isLinkToken, linkCookieName } from '@/lib/developerApps/connectLink';
import { AMOUNT_ERROR, amount } from '@/lib/developerApps/input';
import { returnLocation } from '@/lib/developerApps/returnTo';
import { connectAccounts, loadConnectTarget } from '@/lib/services/developerApps';
import { decideConnect } from '@/lib/treasuryApps';
import { isId, isUuid } from '@/lib/util/ids';

export type ConnectOutcome =
  | { ok: false; error: string }
  | { ok: true; status: 'approved' | 'pending' | 'declined'; grantId: string | null; redirectTo: string | null; note?: string };

export interface ConnectInput {
  appId: string;
  /** The visitor arrived through a customer link; its token is in an HttpOnly cookie. */
  customer: boolean;
  decision: 'approve' | 'decline';
  accountId: number;
  paymentLimit?: string;
  dailyLimit?: string;
  expiresInDays?: number | null;
}

const EXPIRY_DAYS = [30, 90, 365];

/** The customer's decision. The account, app and permissions are all re-checked here. */
export async function decideConnectAction(input: ConnectInput): Promise<ConnectOutcome> {
  const posted: Partial<Record<keyof ConnectInput, unknown>> = Object(input);
  const viewer = await requireLinkedViewer(isUuid(posted.appId) ? `/connect/${posted.appId}` : '/me/apps');
  const { app, version } = await loadConnectTarget(viewer, posted.appId);
  const { decision, accountId, customer, expiresInDays, paymentLimit, dailyLimit } = posted;
  if ((decision !== 'approve' && decision !== 'decline') || !isId(accountId) || typeof customer !== 'boolean'
      || (expiresInDays != null && (typeof expiresInDays !== 'number' || !EXPIRY_DAYS.includes(expiresInDays)))) {
    return { ok: false, error: 'Invalid request.' };
  }
  if (app.status !== 'ACTIVE' || !app.responsibleValid) return { ok: false, error: 'This app cannot be connected right now.' };
  try {
    if (!(await connectAccounts(viewer)).some((a) => a.accountId === accountId)) {
      return { ok: false, error: 'You cannot connect that account.' };
    }
    const spends = decision === 'approve' && version.permissions.includes('payments.create');
    const payment = spends ? amount(paymentLimit) : null;
    const daily = spends ? amount(dailyLimit) : null;
    if (spends && (!payment || !daily)) return { ok: false, error: AMOUNT_ERROR };

    let linkToken: string | undefined;
    if (customer) {
      const value = (await cookies()).get(linkCookieName(app.publicId))?.value;
      if (!isLinkToken(value)) return { ok: false, error: 'Your link was lost. Open the link from the app again.' };
      linkToken = value;
    }

    const result = await decideConnect(app.publicId, {
      decision, accountId,
      ...(linkToken && { linkToken }),
      ...(payment && { paymentLimit: payment }),
      ...(daily && { dailyLimit: daily }),
      ...(decision === 'approve' && typeof expiresInDays === 'number' && { expiresInDays }),
    });
    const status = decision === 'decline' ? 'declined' as const : result.status === 'PENDING' ? 'pending' as const : 'approved' as const;
    const grantId = isUuid(result.grantId) ? result.grantId : null;
    const note = await auditMutation(viewer, {
      action: `app_grant.${decision}`, path: `/connect/${app.publicId}`, targetType: 'app_grant',
      targetId: grantId ?? app.publicId, before: null,
      after: { appId: app.publicId, accountId, status, paymentLimit: payment, dailyLimit: daily },
    });
    return {
      ok: true, status, grantId,
      redirectTo: returnLocation(result.returnUrl, status, grantId ?? undefined),
      ...(note ? { note } : {}),
    };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}
