'use server';
import { cookies } from 'next/headers';
import { actionError } from '@/lib/actionError';
import { auditMutation } from '@/lib/audit';
import { requireLinkedViewer } from '@/lib/auth/linked';
import { LINK_PROBLEM, isLinkToken, linkCookieName } from '@/lib/developerApps/connectLink';
import { AMOUNT_ERROR, amount } from '@/lib/developerApps/input';
import { returnLocation } from '@/lib/developerApps/returnTo';
import { connectAccounts, customerLink, loadConnectTarget } from '@/lib/services/developerApps';
import { TreasuryApiError } from '@/lib/treasury';
import { decideConnect } from '@/lib/treasuryApps';
import { isId, isUuid } from '@/lib/util/ids';

export type ConnectOutcome =
  | { ok: false; error: string }
  | { ok: true; status: 'approved' | 'pending' | 'declined'; grantId: string | null; redirectTo: string | null; note?: string };

export interface ConnectInput {
  appId: string;
  /** The visitor arrived through a customer link; its token is in an HttpOnly cookie. */
  customer: boolean;
  /** The customer reference the page showed for that link. */
  customerRef?: string;
  /** The version the page showed. */
  versionId: number;
  decision: 'approve' | 'decline';
  accountId: number;
  paymentLimit?: string;
  dailyLimit?: string;
  expiresInDays?: number | null;
}

const EXPIRY_DAYS = [30, 90, 365];
const STATUSES = ['approved', 'pending', 'declined'] as const;
const APP_CHANGED = 'This app changed while the page was open. Reload the page and check it again.';

/** The customer's decision. The account, app and permissions are all re-checked here. */
export async function decideConnectAction(input: ConnectInput): Promise<ConnectOutcome> {
  const posted: Partial<Record<keyof ConnectInput, unknown>> = Object(input);
  const viewer = await requireLinkedViewer(isUuid(posted.appId) ? `/connect/${posted.appId}` : '/me/apps');
  const { app, version } = await loadConnectTarget(viewer, posted.appId);
  const { decision, accountId, versionId, customer, customerRef, expiresInDays, paymentLimit, dailyLimit } = posted;
  if ((decision !== 'approve' && decision !== 'decline') || !isId(accountId) || !isId(versionId) || typeof customer !== 'boolean'
      || (expiresInDays != null && (typeof expiresInDays !== 'number' || !EXPIRY_DAYS.includes(expiresInDays)))) {
    return { ok: false, error: 'Invalid request.' };
  }
  if (app.status !== 'ACTIVE' || !app.responsibleValid) return { ok: false, error: 'This app cannot be connected right now.' };
  // Consent covers only what was on the screen.
  if (version.versionId !== versionId) return { ok: false, error: APP_CHANGED };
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
      const link = await customerLink(viewer, app, value);
      if (link.state !== 'open') return { ok: false, error: LINK_PROBLEM[link.state] };
      // Another link opened in this browser replaces the cookie behind an open page.
      if (link.customerRef !== customerRef) return { ok: false, error: 'Your link changed. Reload the page and check it again.' };
      linkToken = value;
    }

    const result = await decideConnect(app.publicId, {
      decision, accountId, versionId,
      ...(linkToken && { linkToken }),
      ...(payment && { paymentLimit: payment }),
      ...(daily && { dailyLimit: daily }),
      ...(decision === 'approve' && typeof expiresInDays === 'number' && { expiresInDays }),
    });
    const status = STATUSES.find((s) => s === result.status);
    const grantId = isUuid(result.grantId) ? result.grantId : null;
    const note = await auditMutation(viewer, {
      action: `app_grant.${decision}`, path: `/connect/${app.publicId}`, targetType: 'app_grant',
      targetId: grantId ?? app.publicId, before: null,
      after: { appId: app.publicId, accountId, versionId, status: status ?? 'unknown', paymentLimit: payment, dailyLimit: daily },
    });
    if (!status || (status === 'pending' && !grantId)) {
      return { ok: false, error: 'The answer could not be read. Check Connected apps before trying again.' };
    }
    return {
      ok: true, status, grantId,
      redirectTo: returnLocation(result.returnUrl, status, grantId ?? undefined),
      ...(note ? { note } : {}),
    };
  } catch (e) {
    if (e instanceof TreasuryApiError && e.code === 'VERSION_CHANGED') return { ok: false, error: APP_CHANGED };
    return { ok: false, error: actionError(e) };
  }
}
