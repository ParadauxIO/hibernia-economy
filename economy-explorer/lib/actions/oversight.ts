'use server';
import { revalidatePath } from 'next/cache';
import { z } from 'zod';
import { requireLinkedViewer } from '@/lib/auth/linked';
import { requirePermission } from '@/lib/auth/access';
import { auditMutation } from '@/lib/audit';
import { requireFeatureEnabled } from '@/lib/featureFlags';
import { interveneDebit, setKeyLimits } from '@/lib/treasury';

const amount = z.string().regex(/^(?:[0-9]{1,17}(?:\.[0-9]{1,2})?)?$/);
const common = { id: z.string().regex(/^[1-9]\d{0,18}$/), reason: z.string().trim().min(1).max(255) };
const schema = z.discriminatedUnion('type', [
  z.object({ ...common, type: z.literal('mandate'), expected: z.enum(['ACTIVE','HELD','SUSPENDED','PENDING']),
    next: z.enum(['HELD','ACTIVE','CANCELLED']) }),
  z.object({ ...common, type: z.literal('limits'), revision: z.number().int().nonnegative(), daily: amount, payment: amount }),
]);

export async function saveOversight(change: unknown) {
  const viewer = await requireLinkedViewer();
  const parsed = schema.safeParse(change);
  if (!parsed.success) return { error: 'Check the reason and any limits. Use positive amounts or zero with up to two decimals.' };
  const input = parsed.data;
  try {
    let note: string | null;
    if (input.type === 'mandate') {
      requirePermission(viewer, 'direct_debits.read');
      requirePermission(viewer, 'direct_debits.manage');
      await requireFeatureEnabled('business.direct_debits');
      await interveneDebit(input.id, input.expected, input.next, input.reason);
      note = await auditMutation(viewer, { path: '/admin/direct-debits', targetType: 'direct_debit', targetId: input.id,
        action: 'direct_debit.update', before: { status: input.expected }, after: { status: input.next, reason: input.reason } });
      revalidatePath('/admin/direct-debits');
      revalidatePath('/me/direct-debits');
    } else {
      requirePermission(viewer, 'api_keys.read');
      requirePermission(viewer, 'api_keys.limits');
      await requireFeatureEnabled('treasury.government_api_keys');
      await setKeyLimits(input.id, input.revision, input.payment, input.daily, input.reason);
      note = await auditMutation(viewer, { path: '/admin/api-keys', targetType: 'api_key', targetId: input.id,
        action: 'api_key.limits', before: { revision: input.revision },
        after: { payment: input.payment, daily: input.daily, reason: input.reason } });
      revalidatePath('/admin/api-keys/' + input.id);
      revalidatePath('/me/developer/keys/' + input.id);
    }
    return { error: null, ...(note ? { note } : {}) };
  } catch {
    return { error: 'Could not confirm the change. Refresh to check the latest state and your permissions before retrying.' };
  }
}
