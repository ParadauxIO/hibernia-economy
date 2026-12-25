'use server';

import { requireLinkedViewer } from '@/lib/auth/linked';
import { requirePermission } from '@/lib/auth/access';
import { auditMutation } from '@/lib/audit';
import { hasFirmAction } from '@/lib/sql/firmAccess';
import { editFirmRole, type RoleEdit } from '@/lib/treasury';
import { isId } from '@/lib/util/ids';
import { actionError } from '@/lib/actionError';

export async function saveFirmRole(id: number, edit: RoleEdit) {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'firm.read');
  // The id is whatever the caller posted. Refuse anything but a firm id before it
  // reaches the access check or the request to treasury-rest-api.
  if (!isId(id)) return 'Invalid request.';
  if (!viewer.minecraftUuid || !await hasFirmAction(id, viewer.minecraftUuid, 'roles.manage')) {
    return 'You no longer have permission to change these roles.';
  }
  try {
    await editFirmRole(id, edit);
  } catch (error) {
    return actionError(error, 'Save could not be confirmed. Reload before trying again.');
  }
  // The change is saved: a failure to record it must not read as a failed save.
  try {
    await auditMutation(viewer, {
      action: 'firm.access.role', path: '/firms/access', targetType: 'firm', targetId: id,
      before: { role: edit.name, revision: edit.revision },
      after: { operation: edit.operation, role: edit.newName ?? edit.name, rank: edit.rank, actions: edit.actions },
    });
  } catch (error) {
    console.warn('[audit] firm role edit saved but not recorded:', error);
  }
  return null;
}
