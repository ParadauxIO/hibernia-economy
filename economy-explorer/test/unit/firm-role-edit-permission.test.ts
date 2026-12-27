import { beforeEach, describe, expect, it, vi } from 'vitest';

const mocks = vi.hoisted(() => ({ seeded: vi.fn() }));
vi.mock('@/lib/sql/role', () => ({ firmRolesManageSeeded: mocks.seeded }));
vi.mock('@/lib/cache', () => ({ memo: (_key: string, _window: number, producer: () => Promise<unknown>) => producer() }));

import { firmRoleEditPermission } from '@/lib/services/firmRoleEdit';

beforeEach(() => vi.resetAllMocks());

describe('firmRoleEditPermission', () => {
  it('is firm.roles.manage once the migration has seeded it', async () => {
    mocks.seeded.mockResolvedValue(true);
    expect(await firmRoleEditPermission()).toBe('firm.roles.manage');
  });

  it('stays firm.read until then', async () => {
    mocks.seeded.mockResolvedValue(false);
    expect(await firmRoleEditPermission()).toBe('firm.read');
  });
});
