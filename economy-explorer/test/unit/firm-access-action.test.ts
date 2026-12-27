import { beforeEach, expect, it, vi } from 'vitest';
import { saveFirmRole } from '@/lib/actions/firmAccess';

const mocks = vi.hoisted(() => ({ check: vi.fn(), edit: vi.fn(), platform: vi.fn(), audit: vi.fn() }));
vi.mock('@/lib/audit', () => ({ auditMutation: mocks.audit }));
vi.mock('@/lib/auth/linked', () => ({ requireLinkedViewer: async () => ({ minecraftUuid: 'editor' }) }));
vi.mock('@/lib/auth/access', () => ({ requirePermission: mocks.platform }));
vi.mock('@/lib/sql/firmAccess', () => ({ hasFirmAction: mocks.check }));
vi.mock('@/lib/treasury', () => ({ editFirmRole: mocks.edit }));
vi.mock('@/lib/services/firmRoleEdit', () => ({ firmRoleEditPermission: async () => 'firm.roles.manage' }));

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

it('records an audit row after a saved change and none for a refused or failed one', async () => {
  mocks.check.mockResolvedValueOnce(true);
  expect(await saveFirmRole(1, { ...edit, actions: [...edit.actions] })).toBeNull();
  expect(mocks.audit).toHaveBeenCalledExactlyOnceWith(expect.anything(), expect.objectContaining({
    action: 'firm.access.role', targetType: 'firm', targetId: 1,
    after: expect.objectContaining({ role: 'Lead', actions: ['money.spend'] }),
  }));
  mocks.audit.mockClear();
  mocks.check.mockResolvedValueOnce(false);
  await saveFirmRole(1, { ...edit, actions: [] });
  mocks.check.mockResolvedValueOnce(true);
  mocks.edit.mockRejectedValueOnce(new Error('Access changed. Reload.'));
  await saveFirmRole(1, { ...edit, actions: [] });
  expect(mocks.audit).not.toHaveBeenCalled();
});

it('refuses a viewer without the platform permission before any check', async () => {
  mocks.platform.mockImplementation(() => { throw new Error('forbidden'); });
  await expect(saveFirmRole(1, { ...edit, actions: [] })).rejects.toThrow('forbidden');
  expect(mocks.check).not.toHaveBeenCalled();
  expect(mocks.edit).not.toHaveBeenCalled();
});

it('still reports the saved change as a success when its audit row cannot be written', async () => {
  mocks.check.mockResolvedValueOnce(true);
  mocks.audit.mockResolvedValueOnce('The change was made, but it could not be recorded in the audit log.');
  expect(await saveFirmRole(1, { ...edit, actions: [] })).toBeNull();
  expect(mocks.edit).toHaveBeenCalledTimes(1);
});
