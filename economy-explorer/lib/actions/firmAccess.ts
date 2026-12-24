'use server';

import { requireLinkedViewer } from '@/lib/auth/linked';
import { requirePermission } from '@/lib/auth/access';
import { hasFirmAction } from '@/lib/sql/firmAccess';
import { editFirmRole, type RoleEdit } from '@/lib/treasury';
import { isId } from '@/lib/util/ids';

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
    return null;
  } catch (error) {
    return error instanceof Error ? error.message : 'Save could not be confirmed. Reload before trying again.';
  }
}
