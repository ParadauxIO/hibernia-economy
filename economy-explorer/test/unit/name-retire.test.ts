import { beforeEach, describe, expect, it, vi } from 'vitest';
import { auditMutation } from '@/lib/audit';
import { loadNameClashes } from '@/lib/services/names';
import { TreasuryApiError, retirePlayerName, treasuryAdminConfigured } from '@/lib/treasury';
import { retireLinkedPlayerName } from '@/lib/services/name-retire';
import type { NameClash } from '@/lib/names/clashes';
import type { Permission } from '@/lib/auth/policy';
import type { Viewer } from '@/lib/auth/viewer';

vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('@/lib/audit', () => ({ auditMutation: vi.fn() }));
vi.mock('@/lib/services/names', () => ({ loadNameClashes: vi.fn() }));
vi.mock('@/lib/treasury', async (importOriginal) => ({
  ...(await importOriginal<Record<string, unknown>>()),
  retirePlayerName: vi.fn(),
  treasuryAdminConfigured: vi.fn(),
}));

const SHERIFF = '00000000-0000-0000-0000-00000000a203';
const KEY = `government-player:203:${SHERIFF}`;
const ALL: Permission[] = ['firm.admin.read', 'account.admin.read', 'account_redirects.manage'];

const viewer = (permissions: Permission[] = ALL): Extract<Viewer, { anon: false }> => ({
  anon: false, linked: true, keycloakSub: 'operator', minecraftUuid: '00000000-0000-0000-0000-00000000a1ce', minecraftName: null,
  role: 'custom', capabilities: [], permissions,
});

const clash = (over: Partial<NameClash> = {}): NameClash => ({
  key: KEY, name: 'Sheriff', kind: 'government-player', action: 'link-identity', firm: null,
  player: { uuid: SHERIFF, name: 'Sheriff' }, government: { id: 203, name: 'Sheriff', archived: false },
  otherGovernment: null, sameOwner: false, linked: true, ownerIsPlayer: true, suggestedName: null, ...over,
});
const report = (...clashes: NameClash[]) => vi.mocked(loadNameClashes).mockResolvedValue({ clashes, truncated: [], limit: 1000 });

beforeEach(() => {
  vi.resetAllMocks();
  report(clash());
  vi.mocked(treasuryAdminConfigured).mockReturnValue(true);
  vi.mocked(retirePlayerName).mockResolvedValue({ playerUuid: SHERIFF, accountId: 203, retiredName: 'Sheriff' });
  vi.mocked(auditMutation).mockResolvedValue(undefined as never);
});

describe('retireLinkedPlayerName', () => {
  it('asks the API for the player, account and name of the row it found, not for anything the browser sent', async () => {
    await expect(retireLinkedPlayerName(viewer(), { key: KEY, confirmation: 'Sheriff' })).resolves.toEqual({});
    expect(retirePlayerName).toHaveBeenCalledExactlyOnceWith(SHERIFF, { expectedAccountId: 203, expectedName: 'Sheriff' });
  });

  it('records who lost which name, and the account that keeps it', async () => {
    const v = viewer();
    await retireLinkedPlayerName(v, { key: KEY, confirmation: 'Sheriff' });
    expect(auditMutation).toHaveBeenCalledExactlyOnceWith(v, {
      action: 'player.name.retire', path: '/admin/names/retire', targetType: 'player', targetId: SHERIFF,
      before: { name: 'Sheriff', accountId: 203 }, after: { name: null, accountId: 203 },
    });
  });

  it('ignores spaces around what was typed, but not a different spelling', async () => {
    await retireLinkedPlayerName(viewer(), { key: KEY, confirmation: '  Sheriff ' });
    expect(retirePlayerName).toHaveBeenCalledTimes(1);

    vi.mocked(retirePlayerName).mockClear();
    for (const typed of ['sheriff', 'Sheriff2', '']) {
      await expect(retireLinkedPlayerName(viewer(), { key: KEY, confirmation: typed })).rejects.toThrow('Retype the name exactly.');
    }
    expect(retirePlayerName).not.toHaveBeenCalled();
    expect(auditMutation).toHaveBeenCalledTimes(1);
  });

  it('needs both read permissions and account_redirects.manage', async () => {
    for (const missing of ALL) {
      await expect(retireLinkedPlayerName(viewer(ALL.filter((p) => p !== missing)), { key: KEY, confirmation: 'Sheriff' })).rejects.toThrow('Forbidden');
    }
    expect(loadNameClashes).not.toHaveBeenCalled();
    expect(retirePlayerName).not.toHaveBeenCalled();
  });

  it('refuses malformed input', async () => {
    for (const raw of [null, {}, { key: KEY }, { key: '', confirmation: 'x' }, { key: KEY, confirmation: 5 }]) {
      await expect(retireLinkedPlayerName(viewer(), raw)).rejects.toThrow('Invalid request.');
    }
    expect(retirePlayerName).not.toHaveBeenCalled();
  });

  it('refuses a row that is gone from the report', async () => {
    report();
    await expect(retireLinkedPlayerName(viewer(), { key: KEY, confirmation: 'Sheriff' })).rejects.toThrow('This name is no longer shared. Refresh the page.');
    expect(retirePlayerName).not.toHaveBeenCalled();
  });

  it('refuses rows that are not a government and player pair marked for linking', async () => {
    const rows: NameClash[] = [
      clash({ kind: 'firm-player', government: null, firm: null }),
      clash({ kind: 'government-firm' }),
      clash({ action: 'review', ownerIsPlayer: false }),
      clash({ player: null }),
      clash({ government: null }),
    ];
    for (const row of rows) {
      report(row);
      await expect(retireLinkedPlayerName(viewer(), { key: KEY, confirmation: 'Sheriff' })).rejects.toThrow('This name is no longer shared. Refresh the page.');
    }
    expect(retirePlayerName).not.toHaveBeenCalled();
  });

  it('asks for a redirect first when the player is not linked', async () => {
    for (const linked of [false, null]) {
      report(clash({ linked }));
      await expect(retireLinkedPlayerName(viewer(), { key: KEY, confirmation: 'Sheriff' })).rejects.toThrow('Add a redirect for this player first.');
    }
    expect(retirePlayerName).not.toHaveBeenCalled();
  });

  it('changes nothing when the Treasury admin API is not configured', async () => {
    vi.mocked(treasuryAdminConfigured).mockReturnValue(false);
    await expect(retireLinkedPlayerName(viewer(), { key: KEY, confirmation: 'Sheriff' })).rejects.toThrow('The Treasury admin API is not configured here, so nothing can be changed.');
    expect(retirePlayerName).not.toHaveBeenCalled();
    expect(auditMutation).not.toHaveBeenCalled();
  });

  it('tells a route the API does not have apart from a redirect that is gone', async () => {
    vi.mocked(retirePlayerName).mockRejectedValue(new TreasuryApiError('The requested resource does not exist.', 404, 'NOT_FOUND'));
    await expect(retireLinkedPlayerName(viewer(), { key: KEY, confirmation: 'Sheriff' })).rejects.toThrow(
      'The Treasury API is older than this page and cannot retire a name yet. Update the API, then try again.',
    );

    vi.mocked(retirePlayerName).mockRejectedValue(new TreasuryApiError('That redirect no longer exists.', 404, 'REDIRECT_NOT_FOUND'));
    await expect(retireLinkedPlayerName(viewer(), { key: KEY, confirmation: 'Sheriff' })).rejects.toThrow('That redirect no longer exists.');

    // A proxy's 404 has no error code: that is not the endpoint answering.
    vi.mocked(retirePlayerName).mockRejectedValue(new TreasuryApiError('Not Found', 404, null));
    await expect(retireLinkedPlayerName(viewer(), { key: KEY, confirmation: 'Sheriff' })).rejects.toThrow('older than this page');
    expect(auditMutation).not.toHaveBeenCalled();
  });

  it('passes on the API\'s own refusals and records nothing', async () => {
    vi.mocked(retirePlayerName).mockRejectedValue(new TreasuryApiError('That player is now called Renamed. Refresh the page.', 409, 'PLAYER_NAME_CHANGED'));
    await expect(retireLinkedPlayerName(viewer(), { key: KEY, confirmation: 'Sheriff' })).rejects.toThrow('That player is now called Renamed. Refresh the page.');
    expect(auditMutation).not.toHaveBeenCalled();
  });

  it('returns a warning, not a failure, when the audit log cannot record a change that was made', async () => {
    vi.mocked(auditMutation).mockResolvedValue('The change was made, but it could not be recorded.');
    await expect(retireLinkedPlayerName(viewer(), { key: KEY, confirmation: 'Sheriff' })).resolves.toEqual({
      warning: 'The change was made, but it could not be recorded.',
    });
    expect(retirePlayerName).toHaveBeenCalledTimes(1);
  });
});
