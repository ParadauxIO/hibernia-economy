'use server';
import { revalidatePath } from 'next/cache';
import { requireLinkedViewer } from '@/lib/auth/linked';
import { removeAccountRedirect, reviewAccountRedirect, saveAccountRedirect, type RedirectReview } from '@/lib/services/accountRedirects';
import { actionError } from '@/lib/actionError';

// Server actions receive whatever the client sends. The service checks the
// account_redirects.manage permission and validates the input.

type Failure = { ok: false; error: string };
type ActionResult = { ok: true; note?: string } | Failure;

function failure(e: unknown): Failure {
  return { ok: false, error: actionError(e) };
}

/** Resolves the player and target for the confirmation step. Changes nothing. */
export async function reviewAccountRedirectAction(input: unknown): Promise<{ ok: true; review: RedirectReview } | Failure> {
  const viewer = await requireLinkedViewer();
  try {
    return { ok: true, review: await reviewAccountRedirect(viewer, input) };
  } catch (e) {
    return failure(e);
  }
}

export async function saveAccountRedirectAction(input: unknown): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  try {
    const note = await saveAccountRedirect(viewer, input);
    revalidatePath('/admin/account-redirects');
    return { ok: true, ...(note ? { note } : {}) };
  } catch (e) {
    return failure(e);
  }
}

export async function removeAccountRedirectAction(input: unknown): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  try {
    const note = await removeAccountRedirect(viewer, input);
    revalidatePath('/admin/account-redirects');
    return { ok: true, ...(note ? { note } : {}) };
  } catch (e) {
    return failure(e);
  }
}
