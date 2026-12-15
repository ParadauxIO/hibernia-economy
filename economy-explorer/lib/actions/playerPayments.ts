'use server';

import { revalidatePath } from 'next/cache';
import { requireLinkedViewer } from '@/lib/auth/linked';
import { requirePermission } from '@/lib/auth/access';
import { requireFeatureEnabled } from '@/lib/featureFlags';
import { decideDebit, payFineNotice } from '@/lib/treasury';

export async function playerPayment(id: string, _previous: string, form: FormData) {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'player.read');
  const action = form.get('action');
  if (!/^[1-9]\d{0,18}$/.test(id)) return 'Invalid request.';
  try {
    if (action === 'pay') {
      await requireFeatureEnabled('treasury.government_api_keys');
      await payFineNotice(id);
      revalidatePath('/me/taxes');
    } else if (action === 'approve' || action === 'decline') {
      await requireFeatureEnabled('business.direct_debits');
      await decideDebit(id, action === 'approve');
      revalidatePath('/me', 'layout');
    } else return 'Choose an action.';
    return '';
  } catch {
    return 'Could not confirm the change. Refresh to check the latest status before retrying.';
  }
}
