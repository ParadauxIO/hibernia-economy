import { firmRolesManageSeeded } from '@/lib/sql/role';
import type { Permission } from '@/lib/auth/policy';

// Once V75 has been seen applied it stays applied, so a positive answer is kept for the
// life of the process. A negative answer is never kept: the migration may run at any
// moment, and a failed check is not an answer at all.
let seen = false;

/**
 * The platform permission that gates web role editing: `firm.roles.manage`
 * once V75 has seeded it, `firm.read` before that (ADT-283). Whether the person
 * may edit a particular firm is still decided by the firm's own permissions.
 *
 * If the migration history cannot be read this throws, so the action fails rather
 * than falling back to a gate that may be the wrong one.
 */
export async function firmRoleEditPermission(): Promise<Permission> {
  if (!seen) seen = await firmRolesManageSeeded();
  return seen ? 'firm.roles.manage' : 'firm.read';
}

/** Test seam: forget a positive answer. */
export function resetFirmRoleEditPermissionForTests(): void {
  seen = false;
}
