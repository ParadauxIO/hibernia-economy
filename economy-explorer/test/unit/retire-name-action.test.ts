import { beforeEach, describe, expect, it, vi } from 'vitest';
import { revalidatePath } from 'next/cache';
import { getViewer } from '@/lib/auth/viewer';
import { retireLinkedPlayerName } from '@/lib/services/name-retire';
import { retirePlayerNameAction } from '@/lib/actions/admin-names';
import { ForbiddenError, UnauthorizedError } from '@/lib/errors';

vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('next/cache', () => ({ revalidatePath: vi.fn() }));
vi.mock('@/lib/audit', () => ({ auditMutation: vi.fn() }));
vi.mock('@/lib/services/names', () => ({ loadNameClashes: vi.fn() }));
vi.mock('@/lib/services/name-retire', () => ({ retireLinkedPlayerName: vi.fn() }));

// The server action around the retire service (PAR-501): what it hands the
// service, what the browser gets back, and when the pages are refreshed.

const viewer = {
  anon: false, linked: true, keycloakSub: 'operator', minecraftUuid: '00000000-0000-0000-0000-00000000a1ce', minecraftName: null,
  role: 'custom', capabilities: [], permissions: [],
} as const;
const input = { key: 'government-player:203:p', confirmation: 'Sheriff' };

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getViewer).mockResolvedValue({ ...viewer, permissions: [] });
  vi.mocked(retireLinkedPlayerName).mockResolvedValue({});
});

describe('retirePlayerNameAction', () => {
  it('passes the signed-in viewer and exactly what the browser sent, then refreshes both pages', async () => {
    await expect(retirePlayerNameAction(input)).resolves.toEqual({ ok: true });
    expect(retireLinkedPlayerName).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ keycloakSub: 'operator' }), input);
    expect(vi.mocked(revalidatePath).mock.calls.map((c) => c[0])).toEqual(['/admin/names', '/admin/account-redirects']);
  });

  it('carries an audit warning through', async () => {
    vi.mocked(retireLinkedPlayerName).mockResolvedValue({ warning: 'could not be recorded' });
    await expect(retirePlayerNameAction(input)).resolves.toEqual({ ok: true, warning: 'could not be recorded' });
    expect(revalidatePath).toHaveBeenCalledTimes(2);
  });

  it('returns a refusal as a result and refreshes nothing', async () => {
    vi.mocked(retireLinkedPlayerName).mockRejectedValue(new Error('Retype the name exactly.'));
    await expect(retirePlayerNameAction(input)).resolves.toEqual({ ok: false, error: 'Retype the name exactly.' });
    expect(revalidatePath).not.toHaveBeenCalled();
  });

  it('throws a permission failure to the caller, as the other actions do', async () => {
    vi.mocked(retireLinkedPlayerName).mockRejectedValue(new ForbiddenError('account_redirects.manage'));
    await expect(retirePlayerNameAction(input)).rejects.toBeInstanceOf(ForbiddenError);
    vi.mocked(retireLinkedPlayerName).mockRejectedValue(new UnauthorizedError());
    await expect(retirePlayerNameAction(input)).rejects.toBeInstanceOf(UnauthorizedError);
    expect(revalidatePath).not.toHaveBeenCalled();
  });

  it('needs a signed-in, linked viewer before it reads anything', async () => {
    vi.mocked(getViewer).mockResolvedValue({ anon: true } as never);
    await expect(retirePlayerNameAction(input)).rejects.toThrow();
    expect(retireLinkedPlayerName).not.toHaveBeenCalled();
  });
});
