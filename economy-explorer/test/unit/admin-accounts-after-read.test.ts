import { beforeEach, expect, it, vi } from 'vitest';
import { renameAccountAction } from '@/lib/actions/admin-accounts';
import { getViewer } from '@/lib/auth/viewer';
import { findAccount } from '@/lib/sql/ledger';
import { renameAccount } from '@/lib/treasury';
import { auditMutation } from '@/lib/audit';

vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('next/cache', () => ({ revalidatePath: vi.fn() }));
vi.mock('@/lib/audit', () => ({ auditMutation: vi.fn() }));
vi.mock('@/lib/sql/ledger', () => ({ findAccount: vi.fn(), canReadAccount: vi.fn(), findTransactionAccountIds: vi.fn() }));
vi.mock('@/lib/sql/firm', () => ({ findFirmByDisplayName: vi.fn(), findFirmById: vi.fn(), isFirmMember: vi.fn(), hasFirmFinancialAccess: vi.fn() }));
vi.mock('@/lib/treasury', () => ({ adminTransfer: vi.fn(), renameAccount: vi.fn(), changeAccountOwner: vi.fn(), archiveAccount: vi.fn(), unarchiveAccount: vi.fn() }));

const account = { display_name: 'Old', owner_uuid: 'u', owner_name: 'Owner', archived: 0, balance: '1.00' };

beforeEach(() => {
  vi.clearAllMocks();
  vi.mocked(getViewer).mockResolvedValue({ anon: false, linked: true, keycloakSub: 'operator', minecraftUuid: '00000000-0000-0000-0000-00000000a1ce', minecraftName: null, role: 'custom', capabilities: [], permissions: ['account.rename'] });
  vi.mocked(renameAccount).mockResolvedValue({} as never);
});

it('reports a committed rename as made when the after-state cannot be read, and carries the audit note', async () => {
  vi.spyOn(console, 'error').mockImplementation(() => {});
  vi.mocked(findAccount).mockResolvedValueOnce(account as never).mockRejectedValueOnce(new Error('replica lag'));
  vi.mocked(auditMutation).mockResolvedValue('The change was made, but it could not be recorded in the audit log.');
  const result = await renameAccountAction(5, 'New');
  expect(result).toMatchObject({ ok: true, note: expect.stringContaining('audit log') });
  expect(auditMutation).toHaveBeenCalledWith(expect.anything(), expect.objectContaining({ after: null }));
});
