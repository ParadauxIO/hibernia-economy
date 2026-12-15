import { beforeEach, expect, it, vi } from 'vitest';
import { saveFirmRole } from '@/lib/actions/firmAccess';

const mocks = vi.hoisted(() => ({ check: vi.fn(), edit: vi.fn(), platform: vi.fn() }));
vi.mock('@/lib/auth/linked', () => ({ requireLinkedViewer: async () => ({ minecraftUuid: 'editor' }) }));
vi.mock('@/lib/auth/access', () => ({ requirePermission: mocks.platform }));
vi.mock('@/lib/sql/firmAccess', () => ({ hasFirmAction: mocks.check }));
vi.mock('@/lib/treasury', () => ({ editFirmRole: mocks.edit }));

const edit = { operation: 'SAVE', name: 'Lead', newName: 'Lead', actions: ['money.spend'], rank: 2, revision: 3 } as const;
beforeEach(() => vi.resetAllMocks());

it('rechecks authority on each submission even for the same signed-in editor', async () => {
  mocks.check.mockResolvedValueOnce(true).mockResolvedValueOnce(false);
  const body = { ...edit, actions: [...edit.actions] };
  expect(await saveFirmRole(1, body)).toBeNull();
  expect(await saveFirmRole(1, body)).toMatch(/no longer/);
  expect(mocks.platform).toHaveBeenCalledTimes(2);
  expect(mocks.check).toHaveBeenLastCalledWith(1, 'editor', 'roles.manage');
  expect(mocks.edit).toHaveBeenCalledExactlyOnceWith(1, body);
});

it('preserves a stale-edit rejection without retrying with a new revision', async () => {
  mocks.check.mockResolvedValue(true);
  mocks.edit.mockRejectedValue(new Error('Access changed. Reload.'));
  expect(await saveFirmRole(1, { ...edit, actions: [] })).toMatch(/Reload/);
  expect(mocks.edit).toHaveBeenCalledTimes(1);
});
