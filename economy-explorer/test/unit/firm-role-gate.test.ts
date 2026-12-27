import { beforeEach, describe, expect, it, vi } from 'vitest';
import { saveFirmRole } from '@/lib/actions/firmAccess';
import { getViewer, type Viewer } from '@/lib/auth/viewer';
import type { Permission } from '@/lib/auth/policy';
import type { RoleEdit } from '@/lib/treasury';

// The platform permission, the linked-viewer guard and the action are real. The
// firm-level check (hasFirmAction) and the REST client are the boundary.
const mocks = vi.hoisted(() => ({ hasFirmAction: vi.fn(), editFirmRole: vi.fn(), auditMutation: vi.fn(), gate: vi.fn() }));
vi.mock('@/lib/services/firmRoleEdit', () => ({ firmRoleEditPermission: mocks.gate }));
vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('next/navigation', () => ({ redirect: (to: string) => { throw new Error(`redirect:${to}`); } }));
vi.mock('@/lib/sql/firmAccess', () => ({ hasFirmAction: mocks.hasFirmAction }));
vi.mock('@/lib/sql/firm', () => ({ findFirmByDisplayName: vi.fn(), findFirmById: vi.fn(), isFirmMember: vi.fn(), hasFirmFinancialAccess: vi.fn() }));
vi.mock('@/lib/sql/ledger', () => ({ findAccount: vi.fn(), canReadAccount: vi.fn(), findTransactionAccountIds: vi.fn() }));
vi.mock('@/lib/treasury', () => ({ editFirmRole: mocks.editFirmRole }));
vi.mock('@/lib/audit', () => ({ auditMutation: mocks.auditMutation }));

const edit: RoleEdit = { operation: 'SAVE', name: 'Lead', newName: null, rank: 1, actions: [], revision: 0 };
const viewerWith = (...permissions: Permission[]): Viewer => ({
  anon: false, keycloakSub: 'sub-alice', minecraftUuid: 'uuid-alice', minecraftName: 'Alice', linked: true,
  role: 'player', capabilities: ['player'], permissions,
});

beforeEach(() => {
  vi.resetAllMocks();
  mocks.gate.mockResolvedValue('firm.roles.manage');
});

describe('saveFirmRole with the real platform permission', () => {
  it('sends an anonymous caller to sign in before any firm check or write', async () => {
    vi.mocked(getViewer).mockResolvedValue({ anon: true, role: null, capabilities: [], permissions: [], keycloakSub: null, minecraftUuid: null, minecraftName: null, linked: false });
    await expect(saveFirmRole(1, edit)).rejects.toThrow(/^redirect:\/api\/auth\/signin/);
    expect(mocks.hasFirmAction).not.toHaveBeenCalled();
    expect(mocks.editFirmRole).not.toHaveBeenCalled();
  });

  it('refuses a viewer without firm.roles.manage, even one with firm.read, before any firm check or write', async () => {
    vi.mocked(getViewer).mockResolvedValue(viewerWith('account.read', 'firm.read'));
    mocks.hasFirmAction.mockResolvedValue(true);
    await expect(saveFirmRole(1, edit)).rejects.toThrow('Forbidden.');
    expect(mocks.hasFirmAction).not.toHaveBeenCalled();
    expect(mocks.editFirmRole).not.toHaveBeenCalled();
    expect(mocks.auditMutation).not.toHaveBeenCalled();
  });

  it('asks the firm-level check for roles.manage, and writes only when it passes', async () => {
    vi.mocked(getViewer).mockResolvedValue(viewerWith('firm.roles.manage'));
    mocks.hasFirmAction.mockResolvedValueOnce(false).mockResolvedValueOnce(true);
    expect(await saveFirmRole(1, edit)).toBe('You no longer have permission to change these roles.');
    expect(mocks.editFirmRole).not.toHaveBeenCalled();
    expect(await saveFirmRole(1, edit)).toBeNull();
    expect(mocks.hasFirmAction).toHaveBeenCalledWith(1, 'uuid-alice', 'roles.manage');
    expect(mocks.editFirmRole).toHaveBeenCalledExactlyOnceWith(1, edit);
  });

  it('keeps the firm.read gate until the permission has been seeded', async () => {
    mocks.gate.mockResolvedValue('firm.read');
    mocks.hasFirmAction.mockResolvedValue(true);
    vi.mocked(getViewer).mockResolvedValue(viewerWith('firm.read'));
    expect(await saveFirmRole(1, edit)).toBeNull();
    vi.mocked(getViewer).mockResolvedValue(viewerWith('firm.roles.manage'));
    await expect(saveFirmRole(1, edit)).rejects.toThrow('Forbidden.');
  });

  it.each([[0], [-1], [1.5], ['1'], ['1/../2'], [null], [undefined], [[1]], [Number.NaN]])('refuses the firm id %j without a firm check or write', async (bad) => {
    vi.mocked(getViewer).mockResolvedValue(viewerWith('firm.roles.manage'));
    expect(await saveFirmRole(bad as never, edit)).toBe('Invalid request.');
    expect(mocks.hasFirmAction).not.toHaveBeenCalled();
    expect(mocks.editFirmRole).not.toHaveBeenCalled();
  });
});
