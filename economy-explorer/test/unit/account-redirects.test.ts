import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Viewer } from '@/lib/auth/viewer';
import type { Permission } from '@/lib/auth/policy';

// What the service decides before it reaches the database or the Treasury admin
// API: who may act, and which input is sent on. The SQL and the audit rows are
// checked against MariaDB in test/integration/accountRedirects.test.ts.
const boundary = vi.hoisted(() => ({
  rest: { setAccountRedirect: vi.fn(), deleteAccountRedirect: vi.fn() },
  audit: { auditMutation: vi.fn(), auditView: vi.fn() },
  redirects: { findAccountRedirect: vi.fn(), listAccountRedirects: vi.fn(), listNameClashesWithoutRedirect: vi.fn(), listRedirectTargets: vi.fn() },
  // lib/auth/access wraps these at import; only findAccount is used here.
  ledger: { findAccount: vi.fn(), canReadAccount: vi.fn(), findTransactionAccountIds: vi.fn(), findReadableAccountIds: vi.fn() },
  firm: { findFirmByDisplayName: vi.fn(), findFirmById: vi.fn(), isFirmMember: vi.fn(), hasFirmFinancialAccess: vi.fn() },
  players: { findPlayerByName: vi.fn(), findPlayerByUuid: vi.fn(), listOwnedAccounts: vi.fn() },
}));
vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('@/lib/treasury', () => boundary.rest);
vi.mock('@/lib/audit', () => boundary.audit);
vi.mock('@/lib/sql/accountRedirects', () => boundary.redirects);
vi.mock('@/lib/sql/ledger', () => boundary.ledger);
vi.mock('@/lib/sql/firm', () => boundary.firm);
vi.mock('@/lib/sql/players', () => boundary.players);

import { removeAccountRedirect, reviewAccountRedirect, saveAccountRedirect } from '@/lib/services/accountRedirects';

const PLAYER = 'a3521f89-b5d0-4860-a0a0-5467f82e3233';
type SignedIn = Extract<Viewer, { anon: false }>;
const viewer = (...permissions: Permission[]): SignedIn => ({
  anon: false, linked: true, keycloakSub: 'sub', minecraftUuid: '00000000-0000-0000-0000-00000000a1ce', minecraftName: 'Alice',
  role: 'custom', capabilities: ['custom'], permissions,
});
const manager = viewer('account_redirects.manage');
const save = (overrides: Record<string, unknown> = {}) =>
  saveAccountRedirect(manager, { playerUuid: PLAYER, accountId: 27107, note: null, expectedAccountId: null, ...overrides });

beforeEach(() => {
  vi.resetAllMocks();
  boundary.rest.setAccountRedirect.mockResolvedValue({ previous: null, current: { playerUuid: PLAYER, accountId: 27107, note: null } });
  boundary.rest.deleteAccountRedirect.mockResolvedValue({ previous: { playerUuid: PLAYER, accountId: 27107, note: null }, current: null });
});

describe('saving a redirect', () => {
  it.each([
    ['nothing', null],
    ['an empty object', {}],
    ['a player that is not a UUID', { playerUuid: 'DCGovernmentOR', accountId: 27107, note: null, expectedAccountId: null }],
    ['a UUID with text after it', { playerUuid: `${PLAYER}/../x`, accountId: 27107, note: null, expectedAccountId: null }],
    ['account 0', { playerUuid: PLAYER, accountId: 0, note: null, expectedAccountId: null }],
    ['a negative account', { playerUuid: PLAYER, accountId: -5, note: null, expectedAccountId: null }],
    ['a fractional account', { playerUuid: PLAYER, accountId: 1.5, note: null, expectedAccountId: null }],
    ['an account id as text', { playerUuid: PLAYER, accountId: '27107', note: null, expectedAccountId: null }],
    ['an account id past INT UNSIGNED', { playerUuid: PLAYER, accountId: 4294967296, note: null, expectedAccountId: null }],
    ['a note that is not text', { playerUuid: PLAYER, accountId: 27107, note: 7, expectedAccountId: null }],
    ['an expected target of 0', { playerUuid: PLAYER, accountId: 27107, note: null, expectedAccountId: 0 }],
    ['no statement of the expected target', { playerUuid: PLAYER, accountId: 27107, note: null }],
  ])('refuses %s without calling the API', async (_label, input) => {
    await expect(saveAccountRedirect(manager, input)).rejects.toThrow('Bad request.');
    expect(boundary.rest.setAccountRedirect).not.toHaveBeenCalled();
    expect(boundary.audit.auditMutation).not.toHaveBeenCalled();
  });

  it('sends the canonical UUID, the trimmed note and the expected target', async () => {
    await save({ playerUuid: PLAYER.toUpperCase(), note: '  legacy ledger ', expectedAccountId: 49929 });
    expect(boundary.rest.setAccountRedirect).toHaveBeenCalledExactlyOnceWith(PLAYER, { accountId: 27107, note: 'legacy ledger', expectedAccountId: 49929 });
  });

  it('stores an empty or blank note as no note', async () => {
    await save({ note: '' });
    await save({ note: ' \n ' });
    expect(boundary.rest.setAccountRedirect.mock.calls.map(([, body]) => body.note)).toEqual([null, null]);
  });

  it('accepts a 255-character note and refuses a longer one', async () => {
    await save({ note: ` ${'n'.repeat(255)} ` });
    expect(boundary.rest.setAccountRedirect).toHaveBeenCalledTimes(1);
    await expect(save({ note: 'n'.repeat(256) })).rejects.toThrow('A note can be at most 255 characters.');
    expect(boundary.rest.setAccountRedirect).toHaveBeenCalledTimes(1);
  });

  it('audits a create when the API reports no previous redirect, and a change when it reports one', async () => {
    await save({ note: 'first' });
    boundary.rest.setAccountRedirect.mockResolvedValue({
      previous: { playerUuid: PLAYER, accountId: 27107, note: 'first' }, current: { playerUuid: PLAYER, accountId: 49929, note: null },
    });
    await save({ accountId: 49929, expectedAccountId: 27107 });
    expect(boundary.audit.auditMutation.mock.calls.map(([, entry]) => entry)).toEqual([
      { action: 'account_redirect.create', path: '/admin/account-redirects', targetType: 'account_redirect', targetId: PLAYER, before: null, after: { accountId: 27107, note: null } },
      { action: 'account_redirect.update', path: '/admin/account-redirects', targetType: 'account_redirect', targetId: PLAYER, before: { accountId: 27107, note: 'first' }, after: { accountId: 49929, note: null } },
    ]);
  });

  it.each([
    ['no permission', viewer()],
    ['only the read permission', viewer('account_redirects.read')],
    ['account.transfer but not this permission', viewer('account.transfer', 'account.read.all')],
  ])('is refused for a viewer with %s', async (_label, who) => {
    await expect(saveAccountRedirect(who, { playerUuid: PLAYER, accountId: 27107, note: null, expectedAccountId: null })).rejects.toThrow('Forbidden.');
    expect(boundary.rest.setAccountRedirect).not.toHaveBeenCalled();
  });
});

describe('removing a redirect', () => {
  it('names the target it expects to remove and audits what the API removed', async () => {
    await removeAccountRedirect(manager, { playerUuid: PLAYER.toUpperCase(), expectedAccountId: 27107 });
    expect(boundary.rest.deleteAccountRedirect).toHaveBeenCalledExactlyOnceWith(PLAYER, 27107);
    expect(boundary.audit.auditMutation).toHaveBeenCalledExactlyOnceWith(manager, {
      action: 'account_redirect.delete', path: '/admin/account-redirects', targetType: 'account_redirect', targetId: PLAYER,
      before: { accountId: 27107, note: null }, after: null,
    });
  });

  it('returns the audit note, and does not throw, when the removal is made but cannot be recorded', async () => {
    boundary.audit.auditMutation.mockResolvedValueOnce('The change was made, but it could not be recorded in the audit log.');
    await expect(removeAccountRedirect(manager, { playerUuid: PLAYER, expectedAccountId: 27107 })).resolves.toContain('audit log');
  });

  it.each([
    ['no expected target', { playerUuid: PLAYER, expectedAccountId: null }],
    ['a missing expected target', { playerUuid: PLAYER }],
    ['a player that is not a UUID', { playerUuid: 'GovInterior', expectedAccountId: 27107 }],
  ])('refuses %s without calling the API', async (_label, input) => {
    await expect(removeAccountRedirect(manager, input)).rejects.toThrow('Bad request.');
    expect(boundary.rest.deleteAccountRedirect).not.toHaveBeenCalled();
  });

  it('is refused without the manage permission', async () => {
    await expect(removeAccountRedirect(viewer('account_redirects.read'), { playerUuid: PLAYER, expectedAccountId: 27107 })).rejects.toThrow('Forbidden.');
    expect(boundary.rest.deleteAccountRedirect).not.toHaveBeenCalled();
  });
});

describe('reviewing a redirect', () => {
  it.each([
    ['nothing', undefined],
    ['a player that is not text', { player: 12, accountId: 27107, expectedAccountId: null }],
    ['player text longer than the form allows', { player: 'x'.repeat(65), accountId: 27107, expectedAccountId: null }],
    ['no target', { player: PLAYER, expectedAccountId: null }],
  ])('refuses %s before reading anything', async (_label, input) => {
    await expect(reviewAccountRedirect(manager, input)).rejects.toThrow('Bad request.');
    for (const group of [boundary.redirects, boundary.ledger, boundary.players]) {
      for (const fn of Object.values(group)) expect(fn).not.toHaveBeenCalled();
    }
  });

  it('reads nothing for a viewer without the manage permission', async () => {
    await expect(reviewAccountRedirect(viewer('account_redirects.read', 'account.read.all'), { player: PLAYER, accountId: 27107, expectedAccountId: null }))
      .rejects.toThrow('Forbidden.');
    for (const fn of Object.values(boundary.players)) expect(fn).not.toHaveBeenCalled();
  });

  it('accepts player text up to the form limit and trims it before the lookup', async () => {
    boundary.players.findPlayerByName.mockResolvedValue(null);
    const padded = `${' '.repeat(24)}DCGovernmentOR${' '.repeat(26)}`;
    expect(padded).toHaveLength(64);
    await expect(reviewAccountRedirect(manager, { player: padded, accountId: 27107, expectedAccountId: null })).rejects.toThrow('No player named “DCGovernmentOR”');
    expect(boundary.players.findPlayerByName).toHaveBeenCalledExactlyOnceWith('DCGovernmentOR');
  });

  it('looks a name up by name and a UUID by UUID, never both', async () => {
    boundary.players.findPlayerByName.mockResolvedValue(null);
    await expect(reviewAccountRedirect(manager, { player: 'DCGovernmentOR', accountId: 27107, expectedAccountId: null })).rejects.toThrow('No player named');
    expect(boundary.players.findPlayerByName).toHaveBeenCalledExactlyOnceWith('DCGovernmentOR');
    expect(boundary.players.findPlayerByUuid).not.toHaveBeenCalled();

    boundary.players.findPlayerByName.mockClear();
    boundary.players.findPlayerByUuid.mockResolvedValue(null);
    boundary.players.listOwnedAccounts.mockResolvedValue([]);
    boundary.redirects.findAccountRedirect.mockResolvedValue(null);
    boundary.ledger.findAccount.mockResolvedValue({ account_id: 27107, account_type: 'GOVERNMENT', display_name: 'DCGovernmentOR', archived: 0 });
    const review = await reviewAccountRedirect(manager, { player: 'A3521F89B5D04860A0A05467F82E3233', accountId: 27107, expectedAccountId: null });
    expect(boundary.players.findPlayerByUuid).toHaveBeenCalledExactlyOnceWith(PLAYER);
    expect(boundary.players.findPlayerByName).not.toHaveBeenCalled();
    expect(review.player).toEqual({ uuid: PLAYER, name: null, known: false, lastSeen: null });
  });
});
