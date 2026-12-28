import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Viewer } from '@/lib/auth/viewer';
import { getViewer } from '@/lib/auth/viewer';
import { PERMISSIONS, type Permission } from '@/lib/auth/policy';
import * as accounts from '@/lib/actions/admin-accounts';
import * as firms from '@/lib/actions/admin-firms';
import * as admin from '@/lib/actions/admin';
import * as apps from '@/lib/actions/admin-apps';
import * as firmAccess from '@/lib/actions/firmAccess';
import * as names from '@/lib/actions/admin-names';
import * as redirects from '@/lib/actions/accountRedirects';
import * as roles from '@/lib/actions/roles';
import * as webhooks from '@/lib/actions/webhooks';

// Keep actions, linked-viewer guards and permission policy real. Replace only
// downstream services/SQL/REST and framework effects; this checks the action
// boundary independently of the services' additional authorization checks.
// The boundary is also where a posted id is checked: an action receives whatever
// its caller sends, whatever type its parameter declares.
const boundary = vi.hoisted(() => {
  const functions = (names: string[]) => Object.fromEntries(names.map(name => [name, vi.fn()]));
  return {
    rest: functions(['adminTransfer', 'renameAccount', 'changeAccountOwner', 'archiveAccount', 'unarchiveAccount',
      'disbandFirm', 'renameFirm', 'updateFirmDetails', 'changeFirmProprietor', 'releaseFirmName', 'setFirmTaxExempt', 'syncFirmAccounts', 'editFirmRole',
      'setRateLimitOverride', 'clearRateLimitOverride', 'revokeApiKey', 'rotateApiKey',
      'createWebhook', 'setWebhookActive', 'setWebhookUrl', 'setWebhookSecret', 'deleteWebhook',
      'setAccountRedirect', 'deleteAccountRedirect', 'retirePlayerName']),
    names: functions(['loadNameClashes', 'findNameHolders']),
    redirect: functions(['findAccountRedirect', 'listAccountRedirects', 'listNameClashesWithoutRedirect', 'listRedirectTargets']),
    player: functions(['findPlayerByName', 'findPlayerByUuid', 'listOwnedAccounts']),
    group: functions(['updateGroupMetadata', 'createGroup', 'deleteGroup', 'getGroup', 'isManualMember',
      'setGroupCapabilities', 'setGroupSyncSource', 'setLuckpermsNode', 'addManualMember', 'removeManualMember', 'resolvePlayerUuid']),
    role: functions(['createRole', 'updateRole', 'deleteRole', 'setDirectRoleMember']),
    ledger: functions(['findAccount', 'canReadAccount', 'findTransactionAccountIds', 'findReadableAccountIds']),
    firm: functions(['getFirmHeader', 'getFirmOperationState', 'findFirmById', 'findFirmByDisplayName', 'isFirmMember', 'hasFirmFinancialAccess']),
    admin: functions(['findAdminApiKey', 'findRateLimitOverride', 'findAdminWebhook']),
    me: functions(['findAccountsForPlayer']),
    apps: functions(['decideAppVersion', 'suspendApp', 'resumeApp', 'setAddressExemption', 'clearAddressExemption']),
    appReads: functions(['findAdminApp', 'listVersions']),
    audit: functions(['auditMutation', 'auditView']),
    cache: { revalidatePath: vi.fn() },
    ssrf: { assertPublicHttpsUrl: vi.fn() },
  };
});
vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
// The Names page actions also ask whether the API is configured and tell its refusals
// apart by class. Neither reads nor changes anything, so neither is part of the boundary.
vi.mock('@/lib/treasury', () => ({ ...boundary.rest, treasuryAdminConfigured: () => true, TreasuryApiError: class extends Error {} }));
vi.mock('@/lib/services/names', () => ({ loadNameClashes: boundary.names.loadNameClashes }));
vi.mock('@/lib/sql/names', () => ({ findNameHolders: boundary.names.findNameHolders }));
vi.mock('@/lib/services/group', () => boundary.group);
vi.mock('@/lib/services/role', () => boundary.role);
vi.mock('@/lib/sql/ledger', () => boundary.ledger);
vi.mock('@/lib/sql/firmAccess', () => ({hasFirmAction: boundary.firm.hasFirmFinancialAccess}));
vi.mock('@/lib/sql/firm', () => boundary.firm);
vi.mock('@/lib/sql/admin', () => boundary.admin);
vi.mock('@/lib/sql/accountRedirects', () => boundary.redirect);
vi.mock('@/lib/sql/players', () => boundary.player);
vi.mock('@/lib/sql/me', () => boundary.me);
vi.mock('@/lib/treasuryApps', () => boundary.apps);
vi.mock('@/lib/sql/developerAppsAdmin', () => boundary.appReads);
vi.mock('@/lib/audit', () => boundary.audit);
vi.mock('@/lib/services/firmRoleEdit', () => ({ firmRoleEditPermission: async () => 'firm.roles.manage' }));
vi.mock('@/lib/util/ssrf', () => boundary.ssrf);
vi.mock('next/cache', () => boundary.cache);
vi.mock('next/navigation', () => ({
  redirect: (url: string) => { throw new Error(`NEXT_REDIRECT:${url}`); },
  unstable_rethrow: (e: unknown) => { if (e instanceof Error && e.message.startsWith('NEXT_REDIRECT')) throw e; },
}));

const uuid = '00000000-0000-0000-0000-00000000a1ce';
const url = 'https://hooks.example.test/events';
const role = { key: 'reader', name: 'Reader', description: null, permissions: [] };
const retryKey = '11111111-1111-4111-8111-111111111111';
const member = (permissions: readonly Permission[]): Extract<Viewer, { anon: false }> => ({
  anon: false, linked: true, keycloakSub: 'player', minecraftUuid: uuid,
  minecraftName: 'Alice', role: 'player', capabilities: ['player'], permissions,
});
const anonymous: Viewer = {
  anon: true, linked: false, keycloakSub: null, minecraftUuid: null,
  minecraftName: null, role: null, capabilities: [], permissions: [],
};

type Outcome = { ok: boolean; error?: string };
type ActionCase = {
  name: string;
  permission: Permission;
  invoke: () => Promise<Outcome>;
  write: ReturnType<typeof vi.fn>;
  /** The same call with a posted value in place of each row id the action takes. */
  withId?: ((id: never) => Promise<Outcome>)[];
  /** The same call with a posted value in place of the player UUID the action takes. */
  withPlayer?: (player: never) => Promise<Outcome>;
  /** Boundary calls the action makes before it looks at the id, which a refusal still makes. */
  beforeId?: ReturnType<typeof vi.fn>[];
  /** Read permissions of the page the action belongs to. The action checks them first, so its caller needs them as well. */
  pageReads?: readonly Permission[];
  /** What those read permissions let the action read before it knows which permission the request needs. */
  readsFirst?: ReturnType<typeof vi.fn>[];
};
const roleEdit = { operation: 'SAVE', name: 'Lead', newName: 'Lead', actions: ['money.spend'], rank: 2, revision: 3 } as const;
/** saveFirmRole answers with an error message, or null once the edit is saved. */
const saveRole = (id: number) => firmAccess.saveFirmRole(id, { ...roleEdit, actions: [...roleEdit.actions] })
  .then((error): Outcome => (error === null ? { ok: true } : { ok: false, error }));
// One clash of each kind the Names page fixes: an active firm to rename, a disbanded one to release,
// and a government account whose player is already linked to it.
const namesPageReads: readonly Permission[] = ['firm.admin.read', 'account.admin.read'];
const namesPage: Pick<ActionCase, 'pageReads' | 'readsFirst'> = { pageReads: namesPageReads, readsFirst: [boundary.names.loadNameClashes!] };
const clashedFirm = (id: number, name: string, archived: boolean) => ({
  key: `firm-player:${id}`, name, kind: 'firm-player', action: archived ? 'release-name' : 'rename-firm',
  firm: { id, name, archived, createdAt: null, proprietorUuid: null, proprietorName: null, liveAccounts: 0, activeShops: 0 },
  player: { uuid, name }, government: null, otherGovernment: null, sameOwner: false,
  linked: null, ownerIsPlayer: null, suggestedName: archived ? null : `${name}-Firm`,
});
const linkedGovernment = {
  key: 'government-player:5', name: 'City Hall', kind: 'government-player', action: 'link-identity', firm: null,
  player: { uuid, name: 'City Hall' }, government: { id: 5, name: 'City Hall', archived: false }, otherGovernment: null,
  sameOwner: false, linked: true, ownerIsPlayer: false, suggestedName: null,
};
const nameClashes = [clashedFirm(7, 'Acme', false), clashedFirm(8, 'Borealis', true), linkedGovernment];
const renameFix = (firmId: number) => names.applyNameFixesAction({ selection: { kind: 'row', key: 'firm-player:7' }, expected: [{ firmId, action: 'rename-firm', newName: 'Acme-Firm' }], confirmation: 'Acme' });
const releaseFix = (firmId: number) => names.applyNameFixesAction({ selection: { kind: 'row', key: 'firm-player:8' }, expected: [{ firmId, action: 'release-name', newName: null }], confirmation: 'Borealis' });
const decideApp = (app: string, version: number) => apps.decideAppVersionAction(app, version, 'APPROVE', '');
const appId = '22222222-2222-4222-8222-222222222222';
const appChange = (permission: Permission, name: string, change: (app: string, reason: string) => Promise<Outcome>, write: string): ActionCase => ({
  name, permission, invoke: () => change(appId, 'because'), write: boundary.apps[write]!, withPlayer: (app) => change(app, 'because'),
});
const cases: ActionCase[] = [
  { name: 'decide on an app version', permission: 'apps.review', invoke: () => decideApp(appId, 4), write: boundary.apps.decideAppVersion!, withId: [(id) => decideApp(appId, id)], withPlayer: (app) => decideApp(app, 4) },
  appChange('apps.suspend', 'suspend an app', apps.suspendAppAction, 'suspendApp'),
  appChange('apps.suspend', 'resume an app', apps.resumeAppAction, 'resumeApp'),
  appChange('apps.suspend', 'exempt an app from the address rule', apps.setAddressExemptionAction, 'setAddressExemption'),
  appChange('apps.suspend', 'remove an address exemption', apps.clearAddressExemptionAction, 'clearAddressExemption'),
  { name: 'transfer money', permission: 'account.transfer', invoke: () => accounts.adminTransferAction({ fromAccountId: 1, toAccountId: 2, amount: '1.00', memo: 'test', idempotencyKey: retryKey }), write: boundary.rest.adminTransfer!, withId: [(id) => accounts.adminTransferAction({ fromAccountId: id, toAccountId: 2, amount: '1.00', memo: 'test', idempotencyKey: retryKey }), (id) => accounts.adminTransferAction({ fromAccountId: 1, toAccountId: id, amount: '1.00', memo: 'test', idempotencyKey: retryKey })] },
  { name: 'rename account', permission: 'account.rename', invoke: () => accounts.renameAccountAction(1, 'Savings'), write: boundary.rest.renameAccount!, withId: [(id) => accounts.renameAccountAction(id, 'Savings')] },
  { name: 'change account owner', permission: 'account.owner.change', invoke: () => accounts.changeAccountOwnerAction(1, uuid), write: boundary.rest.changeAccountOwner!, withId: [(id) => accounts.changeAccountOwnerAction(id, uuid)] },
  { name: 'archive account', permission: 'account.archive', invoke: () => accounts.archiveAccountAction(1), write: boundary.rest.archiveAccount!, withId: [(id) => accounts.archiveAccountAction(id)] },
  { name: 'unarchive account', permission: 'account.archive', invoke: () => accounts.unarchiveAccountAction(1), write: boundary.rest.unarchiveAccount!, withId: [(id) => accounts.unarchiveAccountAction(id)] },
  // The review changes nothing, but it discloses who a UUID is and their wallet: its downstream access is the read.
  { name: 'review account redirect', permission: 'account_redirects.manage', invoke: () => redirects.reviewAccountRedirectAction({ player: uuid, accountId: 5, expectedAccountId: null }), write: boundary.redirect.findAccountRedirect!, withId: [(id) => redirects.reviewAccountRedirectAction({ player: uuid, accountId: id, expectedAccountId: null })] },
  { name: 'save account redirect', permission: 'account_redirects.manage', invoke: () => redirects.saveAccountRedirectAction({ playerUuid: uuid, accountId: 5, note: null, expectedAccountId: null }), write: boundary.rest.setAccountRedirect!, withId: [(id) => redirects.saveAccountRedirectAction({ playerUuid: uuid, accountId: id, note: null, expectedAccountId: null })], withPlayer: (player) => redirects.saveAccountRedirectAction({ playerUuid: player, accountId: 5, note: null, expectedAccountId: null }) },
  { name: 'remove account redirect', permission: 'account_redirects.manage', invoke: () => redirects.removeAccountRedirectAction({ playerUuid: uuid, expectedAccountId: 5 }), write: boundary.rest.deleteAccountRedirect!, withId: [(id) => redirects.removeAccountRedirectAction({ playerUuid: uuid, expectedAccountId: id })], withPlayer: (player) => redirects.removeAccountRedirectAction({ playerUuid: player, expectedAccountId: 5 }) },
  { name: 'disband firm', permission: 'firm.disband', invoke: () => firms.disbandFirmAction(7, 'Acme'), write: boundary.rest.disbandFirm!, withId: [(id) => firms.disbandFirmAction(id, 'Acme')] },
  { name: 'rename firm', permission: 'firm.rename', invoke: () => firms.renameFirmAction(7, 'New Acme'), write: boundary.rest.renameFirm!, withId: [(id) => firms.renameFirmAction(id, 'New Acme')] },
  { name: 'update firm details', permission: 'firm.details.update', invoke: () => firms.updateFirmDetailsAction(7, { discordUrl: null, hqRegion: null }), write: boundary.rest.updateFirmDetails!, withId: [(id) => firms.updateFirmDetailsAction(id, { discordUrl: null, hqRegion: null })] },
  { name: 'change proprietor', permission: 'firm.owner.change', invoke: () => firms.operateFirmAction(7, { operation: 'proprietor', owner: uuid, confirmName: 'Acme' }), write: boundary.rest.changeFirmProprietor!, withId: [(id) => firms.operateFirmAction(id, { operation: 'proprietor', owner: uuid, confirmName: 'Acme' })] },
  { name: 'release firm name', permission: 'firm.name.release', invoke: () => firms.operateFirmAction(7, { operation: 'release-name', confirmName: 'Acme' }), write: boundary.rest.releaseFirmName!, withId: [(id) => firms.operateFirmAction(id, { operation: 'release-name', confirmName: 'Acme' })] },
  { name: 'set firm tax exemption', permission: 'firm.tax.update', invoke: () => firms.operateFirmAction(7, { operation: 'tax-exemption', exempt: true }), write: boundary.rest.setFirmTaxExempt!, withId: [(id) => firms.operateFirmAction(id, { operation: 'tax-exemption', exempt: true })] },
  { name: 'sync firm accounts', permission: 'firm.accounts.sync', invoke: () => firms.operateFirmAction(7, { operation: 'sync-accounts' }), write: boundary.rest.syncFirmAccounts!, withId: [(id) => firms.operateFirmAction(id, { operation: 'sync-accounts' })] },
  // A preview changes nothing; its downstream access is the lookup of who holds the new name.
  { name: 'preview a name fix', permission: 'firm.rename', invoke: () => names.previewNameFixesAction({ kind: 'row', key: 'firm-player:7' }), write: boundary.names.findNameHolders!, ...namesPage },
  { name: 'rename a firm from the Names page', permission: 'firm.rename', invoke: () => renameFix(7), write: boundary.rest.renameFirm!, withId: [(id) => renameFix(id)], ...namesPage },
  { name: 'release a firm name from the Names page', permission: 'firm.name.release', invoke: () => releaseFix(8), write: boundary.rest.releaseFirmName!, withId: [(id) => releaseFix(id)], ...namesPage },
  // Retiring a name posts no id: the player and the account come from the clash report, so all three permissions are checked before it is read.
  { name: 'retire a linked player name', permission: 'account_redirects.manage', invoke: () => names.retirePlayerNameAction({ key: 'government-player:5', confirmation: 'City Hall' }), write: boundary.rest.retirePlayerName!, pageReads: namesPageReads },
  { name: 'create group', permission: 'groups.create', invoke: () => admin.createGroupAction({ name: 'Readers', description: null }), write: boundary.group.createGroup! },
  { name: 'delete group', permission: 'groups.delete', invoke: () => admin.deleteGroupAction(3), write: boundary.group.deleteGroup!, withId: [(id) => admin.deleteGroupAction(id)] },
  { name: 'update group metadata', permission: 'groups.update', invoke: () => admin.updateGroupMetadataAction(3, { name: 'Readers', description: null }), write: boundary.group.updateGroupMetadata!, withId: [(id) => admin.updateGroupMetadataAction(id, { name: 'Readers', description: null })] },
  { name: 'assign group roles', permission: 'groups.roles.update', invoke: () => admin.setGroupCapabilitiesAction(3, ['reader']), write: boundary.group.setGroupCapabilities!, withId: [(id) => admin.setGroupCapabilitiesAction(id, ['reader'])] },
  { name: 'set LuckPerms source', permission: 'groups.sync.update', invoke: () => admin.setLuckpermsNodeAction(3, 'group.reader'), write: boundary.group.setLuckpermsNode!, withId: [(id) => admin.setLuckpermsNodeAction(id, 'group.reader')] },
  { name: 'set Business source', permission: 'groups.sync.update', invoke: () => admin.setGroupSyncSourceAction(3, 'business', '7'), write: boundary.group.setGroupSyncSource!, withId: [(id) => admin.setGroupSyncSourceAction(id, 'business', '7')] },
  { name: 'add group member', permission: 'groups.members.update', invoke: () => admin.addGroupMemberAction(3, uuid), write: boundary.group.addManualMember!, withId: [(id) => admin.addGroupMemberAction(id, uuid)] },
  { name: 'remove group member', permission: 'groups.members.update', invoke: () => admin.removeGroupMemberAction(3, uuid), write: boundary.group.removeManualMember!, withId: [(id) => admin.removeGroupMemberAction(id, uuid)], withPlayer: (player) => admin.removeGroupMemberAction(3, player) },
  { name: 'revoke API key', permission: 'api_keys.revoke', invoke: () => admin.revokeApiKeyAction(4), write: boundary.rest.revokeApiKey!, withId: [(id) => admin.revokeApiKeyAction(id)] },
  { name: 'rotate API key', permission: 'api_keys.rotate', invoke: () => admin.rotateApiKeyAction(4), write: boundary.rest.rotateApiKey!, withId: [(id) => admin.rotateApiKeyAction(id)] },
  { name: 'set rate limit', permission: 'rate_limits.update', invoke: () => admin.setRateLimitAction({ ownerUuid: uuid, multiplier: 2, note: null }), write: boundary.rest.setRateLimitOverride!, withPlayer: (player) => admin.setRateLimitAction({ ownerUuid: player, multiplier: 2, note: null }) },
  { name: 'clear rate limit', permission: 'rate_limits.update', invoke: () => admin.setRateLimitAction({ ownerUuid: uuid, multiplier: 1, note: null }), write: boundary.rest.clearRateLimitOverride!, withPlayer: (player) => admin.setRateLimitAction({ ownerUuid: player, multiplier: 1, note: null }) },
  { name: 'create role', permission: 'roles.create', invoke: () => roles.createRoleAction(role), write: boundary.role.createRole! },
  { name: 'update role', permission: 'roles.update', invoke: () => roles.updateRoleAction(role, 1), write: boundary.role.updateRole! },
  { name: 'delete role', permission: 'roles.delete', invoke: () => roles.deleteRoleAction('reader', 1), write: boundary.role.deleteRole! },
  { name: 'grant direct role', permission: 'roles.assign', invoke: () => roles.setDirectRoleMemberAction('reader', uuid, true), write: boundary.role.setDirectRoleMember! },
  { name: 'revoke direct role', permission: 'roles.assign', invoke: () => roles.setDirectRoleMemberAction('reader', uuid, false), write: boundary.role.setDirectRoleMember! },
  { name: 'create fleet webhook', permission: 'webhooks.create.all', invoke: () => webhooks.adminCreateWebhookAction({ accountId: 1, url }), write: boundary.rest.createWebhook!, withId: [(id) => webhooks.adminCreateWebhookAction({ accountId: id, url })] },
  { name: 'activate fleet webhook', permission: 'webhooks.update.all', invoke: () => webhooks.adminSetWebhookActiveAction(5, true), write: boundary.rest.setWebhookActive!, withId: [(id) => webhooks.adminSetWebhookActiveAction(id, true)] },
  { name: 'update fleet webhook URL', permission: 'webhooks.update.all', invoke: () => webhooks.adminSetWebhookUrlAction(5, url), write: boundary.rest.setWebhookUrl!, withId: [(id) => webhooks.adminSetWebhookUrlAction(id, url)] },
  { name: 'rotate fleet webhook secret', permission: 'webhooks.update.all', invoke: () => webhooks.adminRotateWebhookSecretAction(5), write: boundary.rest.setWebhookSecret!, withId: [(id) => webhooks.adminRotateWebhookSecretAction(id)] },
  { name: 'delete fleet webhook', permission: 'webhooks.delete.all', invoke: () => webhooks.adminDeleteWebhookAction(5), write: boundary.rest.deleteWebhook!, withId: [(id) => webhooks.adminDeleteWebhookAction(id)] },
  { name: 'create personal webhook', permission: 'webhooks.manage', invoke: () => webhooks.createWebhookAction({ scope: 'account', url }), write: boundary.rest.createWebhook! },
  { name: 'create firm webhook', permission: 'webhooks.manage', invoke: () => webhooks.createWebhookAction({ scope: 'firm', firmId: 7, url }), write: boundary.rest.createWebhook!, withId: [(id) => webhooks.createWebhookAction({ scope: 'firm', firmId: id, url })], beforeId: [boundary.ssrf.assertPublicHttpsUrl] },
  { name: 'activate own webhook', permission: 'webhooks.manage', invoke: () => webhooks.setWebhookActiveAction(5, true), write: boundary.rest.setWebhookActive!, withId: [(id) => webhooks.setWebhookActiveAction(id, true)] },
  { name: 'update own webhook URL', permission: 'webhooks.manage', invoke: () => webhooks.setWebhookUrlAction(5, url), write: boundary.rest.setWebhookUrl!, withId: [(id) => webhooks.setWebhookUrlAction(id, url)] },
  { name: 'rotate own webhook secret', permission: 'webhooks.manage', invoke: () => webhooks.rotateWebhookSecretAction(5), write: boundary.rest.setWebhookSecret!, withId: [(id) => webhooks.rotateWebhookSecretAction(id)] },
  { name: 'edit firm role', permission: 'firm.roles.manage', invoke: () => saveRole(7), write: boundary.rest.editFirmRole!, withId: [(id) => saveRole(id)] },
  { name: 'delete own webhook', permission: 'webhooks.manage', invoke: () => webhooks.deleteWebhookAction(5), write: boundary.rest.deleteWebhook!, withId: [(id) => webhooks.deleteWebhookAction(id)] },
];

beforeEach(() => {
  vi.resetAllMocks();
  for (const fn of Object.values(boundary.rest)) {
    fn.mockResolvedValue({ affected: 1, txnId: 9, amount: '1.00', memo: 'test', displayName: 'Acme', accounts: [], expiresAt: '2027-01-01' });
  }
  boundary.ledger.findAccount!.mockImplementation(async (id: number) => id === 5
    ? { account_id: 5, owner_uuid: null, account_type: 'GOVERNMENT', display_name: 'City Hall', balance: '8000.00', archived: 0 }
    : { account_id: 1, owner_uuid: uuid, account_type: 'PERSONAL', display_name: 'Savings', balance: '5.00', archived: 0 });
  boundary.redirect.findAccountRedirect!.mockResolvedValue(null);
  boundary.names.loadNameClashes!.mockResolvedValue({ clashes: nameClashes, truncated: [], limit: 1000 });
  boundary.names.findNameHolders!.mockResolvedValue(new Map());
  boundary.player.findPlayerByUuid!.mockResolvedValue(null);
  boundary.player.listOwnedAccounts!.mockResolvedValue([]);
  boundary.firm.findFirmById!.mockResolvedValue({ firm_id: 7, display_name: 'Acme', archived: 0 });
  boundary.firm.getFirmHeader!.mockResolvedValue({ firm_id: 7, display_name: 'Acme', archived: 0 });
  boundary.firm.getFirmOperationState!.mockResolvedValue({ nameReleased: false, taxExempt: false, accounts: [] });
  boundary.firm.hasFirmFinancialAccess!.mockResolvedValue(true);
  boundary.group.getGroup!.mockResolvedValue({ capabilities: [], syncSources: [], memberCount: 0 });
  boundary.group.resolvePlayerUuid!.mockResolvedValue(uuid);
  boundary.admin.findAdminApiKey!.mockResolvedValue(null);
  boundary.admin.findAdminWebhook!.mockResolvedValue(null);
  boundary.appReads.findAdminApp!.mockResolvedValue({ appId: 1, publicId: appId, status: 'ACTIVE', responsibleUuid: '00000000-0000-0000-0000-000000000b0b', addressExemptReason: null });
  boundary.appReads.listVersions!.mockResolvedValue([{ versionId: 4, state: 'SUBMITTED', name: 'Shop bot' }]);
  boundary.me.findAccountsForPlayer!.mockResolvedValue([{ account_id: 1, account_type: 'PERSONAL', owner_uuid: uuid }]);
});

async function outcome(invoke: ActionCase['invoke']) {
  try { return await invoke(); }
  catch (error) {
    if (!(error instanceof Error)) throw error;
    return { ok: false, error: error.message };
  }
}

function expectNoBoundaryAccess(except: ReturnType<typeof vi.fn>[] = []) {
  for (const boundaryGroup of Object.values(boundary)) {
    for (const fn of Object.values(boundaryGroup)) if (!except.includes(fn)) expect(fn).not.toHaveBeenCalled();
  }
}

describe.each(cases)('$name requires $permission', ({ permission, invoke, write, pageReads = [], readsFirst }) => {
  it('rejects an anonymous caller before any downstream access', async () => {
    vi.mocked(getViewer).mockResolvedValue(anonymous);
    expect(await outcome(invoke)).toMatchObject({ ok: false, error: expect.stringContaining('NEXT_REDIRECT:/api/auth/signin?') });
    expectNoBoundaryAccess();
  });

  it('rejects an unlinked caller even with every permission', async () => {
    vi.mocked(getViewer).mockResolvedValue({ ...member(PERMISSIONS), linked: false, minecraftUuid: null });
    expect(await outcome(invoke)).toMatchObject({ ok: false, error: expect.stringContaining('NEXT_REDIRECT:/link?') });
    expectNoBoundaryAccess();
  });

  it('rejects a linked caller with no permissions', async () => {
    vi.mocked(getViewer).mockResolvedValue(member([]));
    expect(await outcome(invoke)).toMatchObject({ ok: false, error: 'Forbidden.' });
    expectNoBoundaryAccess();
  });

  it('rejects every other grant, even for a viewer labelled admin', async () => {
    vi.mocked(getViewer).mockResolvedValue({ ...member(PERMISSIONS.filter(p => p !== permission)), role: 'admin', capabilities: ['admin'] });
    expect(await outcome(invoke)).toMatchObject({ ok: false, error: 'Forbidden.' });
    expectNoBoundaryAccess(readsFirst);
  });

  it('allows a linked player with the specific grant to reach the downstream write', async () => {
    vi.mocked(getViewer).mockResolvedValue(member([permission, ...pageReads]));
    expect(await invoke()).toMatchObject({ ok: true });
    expect(write).toHaveBeenCalledTimes(1);
  });
});

describe.each(cases.filter((c) => c.pageReads))("$name also requires its page's read permissions", ({ invoke, pageReads }) => {
  it('rejects a caller who lacks any one of them before any downstream access', async () => {
    for (const missing of pageReads!) {
      vi.mocked(getViewer).mockResolvedValue(member(PERMISSIONS.filter(p => p !== missing)));
      expect(await outcome(invoke), `without ${missing}`).toMatchObject({ ok: false, error: 'Forbidden.' });
      expectNoBoundaryAccess();
    }
  });
});

// What a caller can post where an action declares a row id or a player UUID.
const notRowIds: unknown[] = [
  '1#', '1?x=', '1/../2/disband#', '7', '', 1.5, 0, -1, Number.NaN, Number.POSITIVE_INFINITY, 2 ** 53,
  null, undefined, [7], { id: 7 }, true,
];
const notPlayers: unknown[] = ['.', '..', 'not-a-uuid', `${uuid}#`, `${uuid}/../${uuid}`, uuid.replaceAll('-', ''), '', 7, null, undefined, [uuid]];

/** A refusal for the value itself: not a permission failure, and no redirect to sign in. */
async function expectRefused(invoke: () => Promise<Outcome>, given: unknown, except?: ReturnType<typeof vi.fn>[]) {
  const label = `given ${typeof given === 'string' ? JSON.stringify(given) : String(given)}`;
  const result = await outcome(invoke);
  expect(result.ok, label).toBe(false);
  expect(result.error, label).not.toMatch(/^Forbidden\.$|NEXT_REDIRECT/);
  expectNoBoundaryAccess(except);
  vi.clearAllMocks();
}

describe.each(cases.filter((c) => c.withId))('$name checks the row id it is given', ({ permission, withId, beforeId, pageReads = [] }) => {
  it('refuses anything else before any downstream access', async () => {
    vi.mocked(getViewer).mockResolvedValue(member([permission, ...pageReads]));
    for (const invoke of withId!) {
      for (const id of notRowIds) await expectRefused(() => invoke(id as never), id, beforeId);
    }
  });
});

describe.each(cases.filter((c) => c.withPlayer))('$name checks the player it is given', ({ permission, withPlayer, pageReads = [] }) => {
  it('refuses anything but a UUID before any downstream access', async () => {
    vi.mocked(getViewer).mockResolvedValue(member([permission, ...pageReads]));
    for (const player of notPlayers) await expectRefused(() => withPlayer!(player as never), player);
  });
});
