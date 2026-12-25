import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Viewer } from '@/lib/auth/viewer';
import { getViewer } from '@/lib/auth/viewer';
import { searchCounterpartiesAction } from '@/lib/actions/entity';
import { getAuditEntryAction, searchAdminPlayersAction } from '@/lib/actions/admin-audit';
import { setFeatureFlagAction } from '@/lib/actions/featureFlags';
import { deleteGovUnitAction, saveGovUnitAction, setAccountUnitAction } from '@/app/admin/gov-units/actions';
import { setWatchedAction } from '@/app/gov/compliance/actions';
import { searchGovEntitiesAction } from '@/app/gov/actions';
import { searchMyAccountsAction } from '@/app/me/transactions/actions';
import type { Permission } from '@/lib/auth/policy';

// Actions, the linked-viewer guard, the permission policy and the services' own
// gates run for real. Only the viewer, the database layers and framework effects
// are replaced, so each test exercises the gate an action sits behind.
const mocks = vi.hoisted(() => ({
  suggestCounterparties: vi.fn(),
  canReadAccount: vi.fn(),
  findAccount: vi.fn(),
  getAuditEntryDetail: vi.fn(),
  suggestPlayers: vi.fn(),
  setFeatureFlagWrite: vi.fn(),
  gov: {
    listGovUnits: vi.fn(), insertGovUnit: vi.fn(), updateGovUnit: vi.fn(), deleteGovUnit: vi.fn(),
    isActiveGovernmentAccount: vi.fn(), assignGovUnitAccount: vi.fn(), unassignGovUnitAccount: vi.fn(),
    listAssignableGovAccounts: vi.fn(),
  },
  compliance: { accountExists: vi.fn(), addWatch: vi.fn(), removeWatch: vi.fn() },
  findPlayersByPrefix: vi.fn(),
  govScopeOrNull: vi.fn(),
  auditView: vi.fn(),
  revalidatePath: vi.fn(),
  myAccounts: vi.fn(),
  selectAccountLabels: vi.fn(),
}));

vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('next/cache', () => ({ revalidatePath: mocks.revalidatePath }));
vi.mock('next/navigation', () => ({ redirect: (to: string) => { throw new Error(`redirect:${to}`); } }));
vi.mock('@/lib/auth/authjs', () => ({ signIn: vi.fn() }));
vi.mock('@/lib/audit', () => ({ auditView: mocks.auditView, auditMutation: vi.fn() }));
vi.mock('@/lib/sql/ledger', () => ({ findAccount: mocks.findAccount, canReadAccount: mocks.canReadAccount, findTransactionAccountIds: vi.fn() }));
vi.mock('@/lib/sql/firm', () => ({ findFirmByDisplayName: vi.fn(), findFirmById: vi.fn(), isFirmMember: vi.fn(), hasFirmFinancialAccess: vi.fn() }));
vi.mock('@/lib/services/account', () => ({ suggestCounterparties: mocks.suggestCounterparties }));
vi.mock('@/lib/services/market', () => ({ suggestItems: vi.fn() }));
vi.mock('@/lib/services/audit', () => ({ getAuditEntryDetail: mocks.getAuditEntryDetail, suggestPlayers: mocks.suggestPlayers }));
vi.mock('@/lib/sql/featureFlags', () => ({ listFeatureFlags: vi.fn(), lockFeatureFlag: vi.fn(), writeFeatureFlag: mocks.setFeatureFlagWrite }));
vi.mock('@/lib/db', () => ({ db: { transaction: () => ({ execute: () => { throw new Error('database reached'); } }) } }));
vi.mock('@/lib/sql/govUnits', () => mocks.gov);
vi.mock('@/lib/sql/governmentCompliance', () => mocks.compliance);
vi.mock('@/lib/sql/government', () => ({ findPlayersByPrefix: mocks.findPlayersByPrefix }));
vi.mock('@/lib/services/governmentScope', () => ({ govScopeOrNull: mocks.govScopeOrNull }));
vi.mock('@/lib/services/me', () => ({ meGate: (v: Viewer) => (v.anon || !v.minecraftUuid ? { ok: false } : { ok: true, uuid: v.minecraftUuid }), myAccounts: mocks.myAccounts }));
vi.mock('@/lib/services/meTransactions', () => ({ suggestAccounts: () => [] }));
vi.mock('@/lib/sql/me', () => ({ selectAccountLabels: mocks.selectAccountLabels }));

const UUID = '00000000-0000-0000-0000-00000000a1ce';
const viewerWith = (...permissions: Permission[]): Viewer => ({
  anon: false, keycloakSub: 'sub-alice', minecraftUuid: UUID, minecraftName: 'Alice', linked: true,
  role: 'player', capabilities: ['player'], permissions,
});
const as = (...permissions: Permission[]) => vi.mocked(getViewer).mockResolvedValue(viewerWith(...permissions));

beforeEach(() => {
  vi.resetAllMocks();
  as();
});

describe('searchCounterpartiesAction', () => {
  it('returns nothing and reads no history when the viewer cannot view the account', async () => {
    as('account.read');
    mocks.findAccount.mockResolvedValue({ account_id: 5, owner_uuid: 'someone-else' });
    mocks.canReadAccount.mockResolvedValue(false);
    expect(await searchCounterpartiesAction(5, 'counterparty', 'a')).toEqual([]);
    expect(mocks.suggestCounterparties).not.toHaveBeenCalled();
  });

  it('returns nothing without the account.read permission, even for the viewer’s own account', async () => {
    mocks.findAccount.mockResolvedValue({ account_id: 5, owner_uuid: UUID });
    expect(await searchCounterpartiesAction(5, 'counterparty', 'a')).toEqual([]);
    expect(mocks.suggestCounterparties).not.toHaveBeenCalled();
  });

  it('suggests counterparties for an account the viewer owns', async () => {
    as('account.read');
    mocks.findAccount.mockResolvedValue({ account_id: 5, owner_uuid: UUID });
    mocks.suggestCounterparties.mockResolvedValue([{ value: '9', label: 'Bob' }]);
    expect(await searchCounterpartiesAction(5, 'counterparty', 'b')).toEqual([{ value: '9', label: 'Bob' }]);
    expect(mocks.suggestCounterparties).toHaveBeenCalledExactlyOnceWith(5, 'b');
  });

  it.each([[-1], [0], [1.5], ['1'], [null], [Number.NaN], [[5]]])('returns nothing for the account id %j, even for a platform-wide reader', async (bad) => {
    as('account.read.all');
    expect(await searchCounterpartiesAction(bad as never, 'counterparty', 'a')).toEqual([]);
    expect(mocks.suggestCounterparties).not.toHaveBeenCalled();
  });

  it('returns nothing for another field', async () => {
    as('account.read.all');
    expect(await searchCounterpartiesAction(5, 'issuer', 'a')).toEqual([]);
    expect(mocks.suggestCounterparties).not.toHaveBeenCalled();
  });
});

describe('admin audit actions', () => {
  it('getAuditEntryAction refuses a viewer without audit.read and reads nothing', async () => {
    as('api_keys.read');
    expect(await getAuditEntryAction(4)).toEqual({ ok: false, error: 'You need the audit.read permission.' });
    expect(mocks.getAuditEntryDetail).not.toHaveBeenCalled();
  });

  it('getAuditEntryAction reads the entry for a viewer with audit.read', async () => {
    as('audit.read');
    mocks.getAuditEntryDetail.mockResolvedValue({ id: 4 });
    expect(await getAuditEntryAction(4)).toEqual({ ok: true, detail: { id: 4 } });
    expect(mocks.getAuditEntryDetail).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ keycloakSub: 'sub-alice' }), 4);
  });

  it('searchAdminPlayersAction returns nothing for a viewer with neither audit.read nor api_keys.read', async () => {
    as('player.read');
    expect(await searchAdminPlayersAction('actor', 'a')).toEqual([]);
    expect(mocks.suggestPlayers).not.toHaveBeenCalled();
  });

  it.each([['audit.read'], ['api_keys.read']] as const)('searchAdminPlayersAction suggests players to a viewer with %s', async (permission) => {
    as(permission);
    mocks.suggestPlayers.mockResolvedValue([{ value: 'x', label: 'X' }]);
    expect(await searchAdminPlayersAction('owner', 'x')).toEqual([{ value: 'x', label: 'X' }]);
  });

  it('searchAdminPlayersAction returns nothing for an unknown field', async () => {
    as('audit.read');
    expect(await searchAdminPlayersAction('player', 'x')).toEqual([]);
    expect(mocks.suggestPlayers).not.toHaveBeenCalled();
  });
});

describe('setFeatureFlagAction', () => {
  const input = { name: 'business.preview', enabled: true, revision: 1 };

  it('refuses an anonymous caller without reaching the database or revalidating', async () => {
    vi.mocked(getViewer).mockResolvedValue({ anon: true, role: null, capabilities: [], permissions: [], keycloakSub: null, minecraftUuid: null, minecraftName: null, linked: false });
    expect(await setFeatureFlagAction(input)).toEqual({ ok: false, error: 'Sign-in required.' });
    expect(mocks.setFeatureFlagWrite).not.toHaveBeenCalled();
    expect(mocks.revalidatePath).not.toHaveBeenCalled();
  });

  it('refuses a viewer without feature_flags.update before the database is reached', async () => {
    as('feature_flags.read');
    expect(await setFeatureFlagAction(input)).toEqual({ ok: false, error: 'Forbidden.' });
    expect(mocks.setFeatureFlagWrite).not.toHaveBeenCalled();
    expect(mocks.revalidatePath).not.toHaveBeenCalled();
  });
});

describe('government unit actions', () => {
  const REFUSED = { ok: false, error: 'You need the gov_units.manage permission.' };

  it('deleteGovUnitAction refuses a viewer without gov_units.manage and deletes nothing', async () => {
    as('government.read.all');
    expect(await deleteGovUnitAction(3)).toEqual(REFUSED);
    expect(mocks.gov.deleteGovUnit).not.toHaveBeenCalled();
    expect(mocks.revalidatePath).not.toHaveBeenCalled();
  });

  it('setAccountUnitAction refuses a viewer without gov_units.manage and assigns nothing', async () => {
    as('government.read.all');
    expect(await setAccountUnitAction(10, 3)).toEqual(REFUSED);
    expect(await setAccountUnitAction(10, null)).toEqual(REFUSED);
    expect(mocks.gov.assignGovUnitAccount).not.toHaveBeenCalled();
    expect(mocks.gov.unassignGovUnitAccount).not.toHaveBeenCalled();
  });

  it('saveGovUnitAction refuses a viewer without gov_units.manage and writes nothing', async () => {
    as('government.read.all');
    expect(await saveGovUnitAction(null, { slug: 'fin', name: 'Finance' })).toEqual(REFUSED);
    expect(mocks.gov.insertGovUnit).not.toHaveBeenCalled();
  });

  it('a manager can delete a unit, and the action revalidates the pages that show it', async () => {
    as('gov_units.manage');
    mocks.gov.deleteGovUnit.mockResolvedValue(1);
    expect(await deleteGovUnitAction(3)).toEqual({ ok: true });
    expect(mocks.gov.deleteGovUnit).toHaveBeenCalledExactlyOnceWith(3);
    expect(mocks.revalidatePath).toHaveBeenCalledWith('/admin/gov-units');
  });

  it.each([['3'], [null], [undefined], [[3]], [NaN], [-1], [1.5], [0]])('deleteGovUnitAction refuses the unit id %j before the service is reached', async (bad) => {
    as('gov_units.manage');
    expect(await deleteGovUnitAction(bad as never)).toEqual({ ok: false, error: 'Bad request.' });
    expect(mocks.gov.deleteGovUnit).not.toHaveBeenCalled();
  });

  it.each([['3'], [undefined], [[3]], ['10'], [NaN], [-1], [1.5]])('setAccountUnitAction refuses the unit id %j before the service is reached', async (bad) => {
    as('gov_units.manage');
    expect(await setAccountUnitAction(10, bad as never)).toEqual({ ok: false, error: 'Bad request.' });
    expect(await setAccountUnitAction(bad as never, 3)).toEqual({ ok: false, error: 'Bad request.' });
    expect(mocks.gov.isActiveGovernmentAccount).not.toHaveBeenCalled();
  });

  it('a manager cannot put a non-government account in a unit', async () => {
    as('gov_units.manage');
    mocks.gov.isActiveGovernmentAccount.mockResolvedValue(false);
    expect(await setAccountUnitAction(10, 3)).toEqual({ ok: false, error: 'Only active government accounts can be put in a unit.' });
    expect(mocks.gov.assignGovUnitAccount).not.toHaveBeenCalled();
  });
});

describe('government and compliance actions', () => {
  it('setWatchedAction refuses a viewer without the compliance permissions and writes nothing', async () => {
    as('government.read');
    expect(await setWatchedAction(10, true)).toEqual({ ok: false, error: 'You need the compliance permissions to use the watchlist.' });
    expect(mocks.compliance.addWatch).not.toHaveBeenCalled();
    expect(mocks.compliance.removeWatch).not.toHaveBeenCalled();
    expect(mocks.revalidatePath).not.toHaveBeenCalled();
  });

  it.each([['10'], [null], [undefined]])('setWatchedAction refuses the account id %j before any lookup', async (bad) => {
    expect(await setWatchedAction(bad as never, true)).toEqual({ ok: false, error: 'Bad request.' });
    expect(await setWatchedAction(10, 'yes' as unknown as boolean)).toEqual({ ok: false, error: 'Bad request.' });
    expect(mocks.compliance.accountExists).not.toHaveBeenCalled();
  });

  it('searchGovEntitiesAction returns nothing for a viewer with no government scope, and looks nothing up', async () => {
    mocks.govScopeOrNull.mockResolvedValue(null);
    expect(await searchGovEntitiesAction('issuer', 'a')).toEqual([]);
    expect(await searchGovEntitiesAction('account', 'a')).toEqual([]);
    expect(mocks.findPlayersByPrefix).not.toHaveBeenCalled();
  });

  it('searchGovEntitiesAction offers only accounts in the viewer’s scope', async () => {
    mocks.govScopeOrNull.mockResolvedValue({ accounts: [
      { account_id: 101, display_name: 'Treasury' },
      { account_id: 102, display_name: 'Roads' },
    ] });
    expect(await searchGovEntitiesAction('account', 'roa')).toEqual([{ value: '102', label: 'Roads', detail: '#102' }]);
    expect(await searchGovEntitiesAction('account', '#999')).toEqual([]);
  });

  it('searchMyAccountsAction returns nothing for an unlinked viewer', async () => {
    vi.mocked(getViewer).mockResolvedValue({ ...viewerWith('account.read'), minecraftUuid: null, linked: false });
    // The linked-viewer guard sends an unlinked viewer to /link before any lookup.
    await expect(searchMyAccountsAction('account', 'a')).rejects.toThrow(/^redirect:\/link/);
    expect(mocks.myAccounts).not.toHaveBeenCalled();
    expect(mocks.selectAccountLabels).not.toHaveBeenCalled();
  });

  it('searchMyAccountsAction looks up a counterparty by number only for the two allowed fields', async () => {
    as('account.read');
    mocks.myAccounts.mockResolvedValue([]);
    expect(await searchMyAccountsAction('issuer', '#42')).toEqual([]);
    expect(mocks.selectAccountLabels).not.toHaveBeenCalled();
  });
});
