import { beforeEach, describe, expect, it, vi } from 'vitest';

const mocks = vi.hoisted(() => ({ seeded: vi.fn() }));
vi.mock('@/lib/sql/role', () => ({ firmRolesManageSeeded: mocks.seeded }));

import { firmRoleEditPermission, resetFirmRoleEditPermissionForTests } from '@/lib/services/firmRoleEdit';

beforeEach(() => {
  vi.resetAllMocks();
  resetFirmRoleEditPermissionForTests();
});

describe('firmRoleEditPermission', () => {
  it('is firm.roles.manage once the migration has seeded it', async () => {
    mocks.seeded.mockResolvedValue(true);
    expect(await firmRoleEditPermission()).toBe('firm.roles.manage');
  });

  it('stays firm.read until then, and asks again each time rather than keeping the negative answer', async () => {
    mocks.seeded.mockResolvedValue(false);
    expect(await firmRoleEditPermission()).toBe('firm.read');
    mocks.seeded.mockResolvedValue(true);
    expect(await firmRoleEditPermission()).toBe('firm.roles.manage');
  });

  it('fails instead of falling back to firm.read when the history cannot be read, and recovers afterwards', async () => {
    mocks.seeded.mockRejectedValueOnce(new Error('connection lost'));
    await expect(firmRoleEditPermission()).rejects.toThrow('connection lost');
    mocks.seeded.mockResolvedValue(true);
    expect(await firmRoleEditPermission()).toBe('firm.roles.manage');
  });

  it('keeps a positive answer for the life of the process', async () => {
    mocks.seeded.mockResolvedValueOnce(true);
    expect(await firmRoleEditPermission()).toBe('firm.roles.manage');
    mocks.seeded.mockRejectedValue(new Error('connection lost'));
    expect(await firmRoleEditPermission()).toBe('firm.roles.manage');
    expect(mocks.seeded).toHaveBeenCalledTimes(1);
  });
});
