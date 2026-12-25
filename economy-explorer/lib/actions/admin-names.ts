'use server';

import { z } from 'zod';
import { revalidatePath } from 'next/cache';
import { requireLinkedViewer } from '@/lib/auth/linked';
import { requirePermission } from '@/lib/auth/access';
import { auditMutation } from '@/lib/audit';
import { ForbiddenError, UnauthorizedError } from '@/lib/errors';
import { firmSnapshot } from '@/lib/actions/firm-snapshot';
import { FIX_ACTIONS, MAX_BULK_FIRMS, bulkConfirmationPhrase, type FixAction, type FixSelection, type FixPlan, type PlannedFix } from '@/lib/names/fixes';
import { loadNameClashes } from '@/lib/services/names';
import { retireLinkedPlayerName } from '@/lib/services/name-retire';
import { planFixes, resolveSelection } from '@/lib/services/name-fixes';
import { getFirmHeader, getFirmOperationState } from '@/lib/sql/firm';
import { TreasuryApiError, releaseFirmName, renameFirm, treasuryAdminConfigured } from '@/lib/treasury';

// Fix name clashes from /admin/names (PAR-501): a dry run that changes nothing,
// then an apply that re-plans on the server and only does what was previewed.
// Each firm is one REST call, in sequence and isolated, so one failure never
// stops the rest. The REST endpoints stay the authority: they re-check the
// firm's state and name collisions in their own transaction.

const selectionSchema = z.discriminatedUnion('kind', [
  z.object({ kind: z.literal('row'), key: z.string().min(1).max(200), newName: z.string().max(200).nullish() }),
  z.object({ kind: z.literal('bulk'), action: z.enum(FIX_ACTIONS), query: z.string().max(4000) }),
]);

const expectedSchema = z.array(z.object({
  firmId: z.number().int().positive(),
  action: z.enum(FIX_ACTIONS),
  newName: z.string().max(200).nullable(),
})).min(1).max(MAX_BULK_FIRMS);

const applySchema = z.object({ selection: selectionSchema, expected: expectedSchema, confirmation: z.string().max(200) });

const PERMISSION = { 'rename-firm': 'firm.rename', 'release-name': 'firm.name.release' } as const;

/** A permission failure is thrown to the caller, as in the other admin actions; anything else becomes a result. */
function rethrowAccess(e: unknown): void {
  if (e instanceof ForbiddenError || e instanceof UnauthorizedError) throw e;
}

/** Sign-in, the page's two read permissions and the permission for the fix the selection performs. */
async function authorise() {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'firm.admin.read');
  requirePermission(viewer, 'account.admin.read');
  return { viewer, check: (a: FixAction) => requirePermission(viewer, PERMISSION[a]) };
}

export type PreviewResult =
  | {
      ok: true;
      action: FixAction;
      plan: FixPlan;
      /** Firms the selection covers; `capped` means only the first MAX_BULK_FIRMS are in the plan. */
      matching: number;
      capped: boolean;
      cap: number;
      /** What staff retype to apply: the firm's name for one row, a phrase naming the count for bulk. */
      confirmation: string;
      single: boolean;
    }
  | { ok: false; error: string };

/** The dry run: reloads the clash report and returns the plan. Changes nothing. */
export async function previewNameFixesAction(rawSelection: unknown): Promise<PreviewResult> {
  const { check } = await authorise();
  const parsed = selectionSchema.safeParse(rawSelection);
  if (!parsed.success) return { ok: false, error: 'Invalid selection.' };
  const selection: FixSelection = parsed.data;
  try {
    const { clashes } = await loadNameClashes();
    const resolved = resolveSelection(clashes, selection);
    if ('error' in resolved) return { ok: false, error: resolved.error };
    check(resolved.action);
    const plan = await planFixes(clashes, resolved.requests);
    const firmName = clashes.find((c) => c.firm?.id === resolved.requests[0]?.firmId)?.firm?.name ?? '';
    return {
      ok: true,
      action: resolved.action,
      plan,
      matching: resolved.matching,
      capped: resolved.capped,
      cap: MAX_BULK_FIRMS,
      confirmation: resolved.single ? firmName : bulkConfirmationPhrase(resolved.action, plan.fixes.length),
      single: resolved.single,
    };
  } catch (e) {
    rethrowAccess(e);
    return { ok: false, error: e instanceof Error ? e.message : String(e) };
  }
}

/** What happened to one firm. */
export type FixResult = {
  firmId: number;
  firmName: string;
  action: FixAction;
  newName: string | null;
} & (
  | {
      status: 'applied';
      /**
       * Rename only. `renamed`: these account labels were renamed with the firm
       * (an empty list means none carried the old name). `unconfirmed`: the REST
       * API did not report account labels, so it is too old to have renamed them.
       */
      labels?: { state: 'renamed'; accountIds: number[] } | { state: 'unconfirmed' };
      /** The change went through but could not be written to the audit log. */
      warning?: string;
    }
  | { status: 'failed'; error: string; httpStatus: number | null; code: string | null }
  | { status: 'changed'; message: string }
  /** Left alone because an earlier rename in the same request showed the REST API is too old. */
  | { status: 'not-attempted'; message: string }
);

export type ApplyResult =
  | { ok: true; results: FixResult[]; applied: number; failed: number; changed: number; notAttempted: number }
  | { ok: false; error: string };

async function applyOne(viewer: Awaited<ReturnType<typeof requireLinkedViewer>>, fix: PlannedFix): Promise<FixResult> {
  const base = { firmId: fix.firmId, firmName: fix.firmName, action: fix.action, newName: fix.newName };
  let result: Awaited<ReturnType<typeof renameFirm>> | Awaited<ReturnType<typeof releaseFirmName>>;
  let before: Record<string, unknown> | null;
  try {
    if (fix.action === 'rename-firm') {
      const header = firmSnapshot(await getFirmHeader(fix.firmId));
      before = header && { displayName: header.displayName };
      result = await renameFirm(fix.firmId, fix.newName!, { renameCorporateAccount: true });
    } else {
      const header = await getFirmHeader(fix.firmId);
      before = { ...firmSnapshot(header), ...await getFirmOperationState(fix.firmId) };
      result = await releaseFirmName(fix.firmId);
    }
  } catch (e) {
    return {
      ...base,
      status: 'failed',
      error: e instanceof Error ? e.message : String(e),
      httpStatus: e instanceof TreasuryApiError ? e.status : null,
      code: e instanceof TreasuryApiError ? e.code : null,
    };
  }

  const labels = fix.action === 'rename-firm'
    ? ('renamedAccountIds' in result && Array.isArray(result.renamedAccountIds)
        ? { state: 'renamed' as const, accountIds: result.renamedAccountIds }
        : { state: 'unconfirmed' as const })
    : undefined;

  // The firm is already changed: an audit failure must not turn into a failed fix.
  let warning: string | undefined;
  try {
    if (fix.action === 'rename-firm') {
      await auditMutation(viewer, {
        action: 'firm.rename', path: '/admin/names/rename', targetType: 'firm', targetId: fix.firmId,
        before, after: { displayName: (result as { displayName: string }).displayName, ...(labels?.state === 'renamed' && { renamedAccountIds: labels.accountIds }) },
      });
    } else {
      await auditMutation(viewer, {
        action: 'firm.name.release', path: '/admin/names/release', targetType: 'firm', targetId: fix.firmId,
        before, after: { ...firmSnapshot(await getFirmHeader(fix.firmId)), ...await getFirmOperationState(fix.firmId), result },
      });
    }
  } catch (e) {
    warning = `The change was made but could not be recorded in the audit log: ${e instanceof Error ? e.message : String(e)}`;
  }
  return { ...base, status: 'applied', ...(labels && { labels }), ...(warning && { warning }) };
}

/**
 * Apply a previewed plan. Re-plans on the server from the selection and applies
 * only the previewed firms whose fresh plan still matches (same operation and
 * same new name); anything else is reported as changed since the preview.
 *
 * A rename that comes back without account labels means the REST API is older
 * than this page and renamed the firm only. The request stops there: carrying on
 * would leave every remaining firm findable by its old name through its account
 * label, each one to be corrected by hand.
 */
export async function applyNameFixesAction(raw: unknown): Promise<ApplyResult> {
  const { viewer, check } = await authorise();
  const parsed = applySchema.safeParse(raw);
  if (!parsed.success) return { ok: false, error: 'Invalid request.' };
  const { selection, expected, confirmation } = parsed.data;
  if (new Set(expected.map((e) => e.firmId)).size !== expected.length) return { ok: false, error: 'Invalid request.' };
  if (!treasuryAdminConfigured()) return { ok: false, error: 'The Treasury admin API is not configured here, so nothing can be applied.' };

  let fresh: FixPlan;
  let typed: string;
  try {
    const { clashes } = await loadNameClashes();
    const resolved = resolveSelection(clashes, selection);
    if ('error' in resolved) return { ok: false, error: resolved.error };
    check(resolved.action);
    if (resolved.single) {
      const only = expected[0];
      if (expected.length !== 1 || !only || only.firmId !== resolved.requests[0]?.firmId) return { ok: false, error: 'Invalid request.' };
      typed = clashes.find((c) => c.firm?.id === only.firmId)?.firm?.name ?? '';
    } else {
      typed = bulkConfirmationPhrase(resolved.action, expected.length);
    }
    if (!typed || confirmation.trim() !== typed) {
      return { ok: false, error: resolved.single ? 'Retype the firm name exactly.' : `Type ${typed} exactly to confirm.` };
    }
    fresh = await planFixes(clashes, resolved.requests);
  } catch (e) {
    rethrowAccess(e);
    return { ok: false, error: e instanceof Error ? e.message : String(e) };
  }

  const results: FixResult[] = [];
  let olderApi = false;
  for (const want of expected) {
    const fix = fresh.fixes.find((f) => f.firmId === want.firmId && f.action === want.action && f.newName === want.newName);
    if (!fix) {
      const skipped = fresh.skipped.find((s) => s.firmId === want.firmId);
      results.push({
        firmId: want.firmId,
        firmName: skipped?.firmName ?? `firm #${want.firmId}`,
        action: want.action,
        newName: want.newName,
        status: 'changed',
        message: `Changed since the preview, so it was not applied. ${skipped?.message ?? 'Preview it again.'}`,
      });
      continue;
    }
    if (olderApi) {
      results.push({
        firmId: fix.firmId,
        firmName: fix.firmName,
        action: fix.action,
        newName: fix.newName,
        status: 'not-attempted',
        message: 'Not attempted: the Treasury API is older than this page and does not rename account labels. Update the API, then run this again.',
      });
      continue;
    }
    const result = await applyOne(viewer, fix);
    results.push(result);
    if (result.status === 'applied' && result.labels?.state === 'unconfirmed') olderApi = true;
  }

  revalidatePath('/admin/names');
  revalidatePath('/admin/firms');
  return {
    ok: true,
    results,
    applied: results.filter((r) => r.status === 'applied').length,
    failed: results.filter((r) => r.status === 'failed').length,
    changed: results.filter((r) => r.status === 'changed').length,
    notAttempted: results.filter((r) => r.status === 'not-attempted').length,
  };
}

export type RetireNameResult = { ok: true; warning?: string } | { ok: false; error: string };

/**
 * Retire the player name of one linked government and player row. The browser
 * sends the row key and what was typed; the service reloads the report and
 * checks both, and the Treasury API checks the rest in its own transaction.
 */
export async function retirePlayerNameAction(raw: unknown): Promise<RetireNameResult> {
  const viewer = await requireLinkedViewer();
  try {
    const { warning } = await retireLinkedPlayerName(viewer, raw);
    revalidatePath('/admin/names');
    revalidatePath('/admin/account-redirects');
    return { ok: true, ...(warning && { warning }) };
  } catch (e) {
    rethrowAccess(e);
    return { ok: false, error: e instanceof Error ? e.message : String(e) };
  }
}
