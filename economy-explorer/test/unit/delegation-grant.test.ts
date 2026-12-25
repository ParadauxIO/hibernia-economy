import { describe, expect, it, vi } from 'vitest';
vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('@/lib/db', () => ({ db: {} }));
vi.mock('@/lib/sql/role', () => ({}));

import { canGrantRole } from '@/lib/auth/delegation';
import type { Permission } from '@/lib/auth/policy';

const p = (...x: string[]) => x as Permission[];

describe('canGrantRole', () => {
  it('allows a role whose permissions are all held', () => {
    expect(canGrantRole(p('a', 'b', 'c'), { permissions: p('a', 'b') })).toBe(true);
  });

  it('refuses a role carrying a permission the viewer lacks', () => {
    expect(canGrantRole(p('a'), { permissions: p('a', 'b') })).toBe(false);
  });

  it('allows a role with no permissions', () => {
    expect(canGrantRole([], { permissions: [] })).toBe(true);
  });
});
