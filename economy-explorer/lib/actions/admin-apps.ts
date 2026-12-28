'use server';

import { revalidatePath } from 'next/cache';
import { actionError } from '@/lib/actionError';
import { requirePermission } from '@/lib/auth/access';
import { requireLinkedViewer } from '@/lib/auth/linked';
import { changeApp, decideVersion, type AppChange, type ChangeOutcome } from '@/lib/services/developerAppsAdmin';
import type { ReviewDecision } from '@/lib/treasuryApps';
import { isId, isUuid } from '@/lib/util/ids';

// Staff decisions on developer apps. An action receives whatever its caller
// posts, so each one checks the linked viewer, the permission and then the
// types before the service reads or changes anything.

type ActionResult = { ok: boolean; error?: string; note?: string };

const INVALID: ActionResult = { ok: false, error: 'Invalid request.' };
const DECISIONS: readonly ReviewDecision[] = ['APPROVE', 'REJECT', 'REQUEST_CHANGES'];
const NOTE_MAX = 1000;
const REASON_MAX = 500;

const text = (value: unknown, max: number): string | null =>
  typeof value === 'string' && value.trim().length <= max ? value.trim() : null;

async function outcome(appId: string, run: () => Promise<ChangeOutcome>): Promise<ActionResult> {
  try {
    const result = await run();
    if ('refused' in result) return { ok: false, error: result.refused };
    revalidatePath('/admin/apps');
    revalidatePath(`/admin/apps/${appId}`);
    return { ok: true, ...(result.note ? { note: result.note } : {}) };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

export async function decideAppVersionAction(appId: string, versionId: number, decision: ReviewDecision, note: string): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'apps.review');
  const reason = text(note, NOTE_MAX);
  if (!isUuid(appId) || !isId(versionId) || !DECISIONS.includes(decision) || reason === null) return INVALID;
  if (decision !== 'APPROVE' && !reason) return { ok: false, error: 'Write a note for the developer.' };
  return outcome(appId, () => decideVersion(viewer, appId, versionId, decision, reason));
}

async function withReason(appId: string, reason: string, change: AppChange): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'apps.suspend');
  const why = text(reason, REASON_MAX);
  if (!isUuid(appId) || why === null) return INVALID;
  if (!why) return { ok: false, error: 'Give a reason.' };
  return outcome(appId, () => changeApp(viewer, appId, change, why));
}

export async function suspendAppAction(appId: string, reason: string): Promise<ActionResult> {
  return withReason(appId, reason, 'suspend');
}

export async function resumeAppAction(appId: string, reason: string): Promise<ActionResult> {
  return withReason(appId, reason, 'resume');
}

export async function setAddressExemptionAction(appId: string, reason: string): Promise<ActionResult> {
  return withReason(appId, reason, 'exempt');
}

export async function clearAddressExemptionAction(appId: string, reason: string): Promise<ActionResult> {
  return withReason(appId, reason, 'unexempt');
}
