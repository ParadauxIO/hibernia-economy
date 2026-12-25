import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Viewer } from '@/lib/auth/viewer';
import { getViewer } from '@/lib/auth/viewer';
import { createRoleAction, deleteRoleAction } from '@/lib/actions/roles';

// The linked-viewer guard's redirect() must propagate out of a role action; it
// is not a failure to report back as an error result.
const mocks = vi.hoisted(() => ({ createRole: vi.fn(), deleteRole: vi.fn() }));

vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('next/cache', () => ({ revalidatePath: vi.fn() }));
vi.mock('next/navigation', () => ({
  redirect: (to: string) => { throw new Error(`NEXT_REDIRECT:${to}`); },
  // Next's own control-flow errors propagate; anything else is left to the caller.
  unstable_rethrow: (e: unknown) => { if (e instanceof Error && e.message.startsWith('NEXT_REDIRECT')) throw e; },
}));
vi.mock('@/lib/services/role', () => ({ createRole: mocks.createRole, updateRole: vi.fn(), deleteRole: mocks.deleteRole, setDirectRoleMember: vi.fn() }));
vi.mock('@/lib/services/group', () => ({ resolvePlayerUuid: vi.fn() }));

const input = { key: 'reader', name: 'Reader', description: '', capabilities: [] } as never;

describe('role actions and the linked-viewer guard', () => {
  beforeEach(() => vi.clearAllMocks());

  it('lets an anonymous viewer be redirected to sign-in instead of returning an error result', async () => {
    vi.mocked(getViewer).mockResolvedValue({ anon: true, linked: false, permissions: new Set() } as unknown as Viewer);
    await expect(createRoleAction(input)).rejects.toThrow(/NEXT_REDIRECT:\/api\/auth\/signin/);
    await expect(deleteRoleAction('reader', 1)).rejects.toThrow(/NEXT_REDIRECT/);
    expect(mocks.createRole).not.toHaveBeenCalled();
  });

  it('lets an unlinked viewer be redirected to the link page', async () => {
    vi.mocked(getViewer).mockResolvedValue({ anon: false, linked: false, minecraftUuid: null, permissions: new Set() } as unknown as Viewer);
    await expect(createRoleAction(input)).rejects.toThrow(/NEXT_REDIRECT:\/link/);
  });

  it('returns an identity outage as an error result, not a crash', async () => {
    vi.mocked(getViewer).mockResolvedValue({ anon: false, linked: true, identityUnavailable: true, minecraftUuid: 'u', permissions: new Set() } as unknown as Viewer);
    expect(await createRoleAction(input)).toEqual({ ok: false, error: 'Link verification unavailable. Try again later.' });
  });

  it('still returns a permission failure as an error result for a linked viewer', async () => {
    vi.mocked(getViewer).mockResolvedValue({ anon: false, linked: true, minecraftUuid: 'u', permissions: new Set() } as unknown as Viewer);
    const r = await createRoleAction(input);
    expect(r.ok).toBe(false);
    expect(mocks.createRole).not.toHaveBeenCalled();
  });
});
