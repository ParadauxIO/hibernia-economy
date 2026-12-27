import { memo } from '@/lib/cache';
import { firmRolesManageSeeded } from '@/lib/sql/role';
import type { Permission } from '@/lib/auth/policy';

const ONE_MINUTE = 60_000;

/**
 * The platform permission that gates web role editing: `firm.roles.manage`
 * once V75 has seeded it, `firm.read` before that (ADT-283). Whether the person
 * may edit a particular firm is still decided by the firm's own permissions.
 */
export async function firmRoleEditPermission(): Promise<Permission> {
  const seeded = await memo('firm-roles-manage-seeded:v1', ONE_MINUTE, firmRolesManageSeeded);
  return seeded ? 'firm.roles.manage' : 'firm.read';
}
