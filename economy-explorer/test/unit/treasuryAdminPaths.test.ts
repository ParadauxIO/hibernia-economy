import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type * as TreasuryModule from '@/lib/treasury';

vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn().mockResolvedValue({ anon: true }) }));

type Treasury = typeof TreasuryModule;

async function load(): Promise<Treasury> {
  vi.resetModules();
  vi.stubEnv('TREASURY_API_BASE_URL', 'https://treasury.test/');
  vi.stubEnv('TREASURY_ADMIN_TOKEN', 'service-token');
  return import('@/lib/treasury');
}

const fetchMock = vi.fn();
beforeEach(() => {
  fetchMock.mockReset().mockImplementation(async () => new Response('{}', { status: 200 }));
  vi.stubGlobal('fetch', fetchMock);
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
});

const PLAYER = '0b5a1c2d-3e4f-4a5b-8c6d-7e8f9a0b1c2d';
const OWNER = { ownerUuid: PLAYER };
const edit = { operation: 'SAVE', name: 'Lead', newName: null, rank: 1, actions: [], revision: 0 } as const;
const transfer = { fromAccountId: 1, toAccountId: 2, amount: '5.00', memo: 'm' };
const redirect = { accountId: 5, note: null, expectedAccountId: null };
const retire = { expectedAccountId: 5, expectedName: 'City Hall' };
const webhook = { ownerUuid: PLAYER, keyType: 'PERSONAL', accountId: 1, firmId: null, targetUrl: 'https://hooks.test/', secret: 's' } as const;

/** What the client sends: the method, and the path and query as `fetch` resolves them. */
function sent(): string {
  expect(fetchMock).toHaveBeenCalledTimes(1);
  const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
  const resolved = new URL(url);
  // Nothing in the URL may be rewritten on the way out: no `..`, no fragment.
  expect(resolved.href).toBe(url);
  expect(resolved.hash).toBe('');
  return `${init.method} ${resolved.pathname}${resolved.search}`;
}

// Every admin endpoint the explorer calls, with the request each client function sends.
const requests: [name: string, call: (t: Treasury) => Promise<unknown>, request: string][] = [
  ['disbandFirm', (t) => t.disbandFirm(7), 'POST /api/v1/admin/firms/7/disband'],
  ['renameFirm', (t) => t.renameFirm(7, 'Acme'), 'POST /api/v1/admin/firms/7/rename'],
  ['updateFirmDetails', (t) => t.updateFirmDetails(7, { hqRegion: 'north' }), 'PATCH /api/v1/admin/firms/7'],
  ['changeFirmProprietor', (t) => t.changeFirmProprietor(7, 'Alex'), 'PATCH /api/v1/admin/firms/7/proprietor'],
  ['releaseFirmName', (t) => t.releaseFirmName(7), 'POST /api/v1/admin/firms/7/release-name'],
  ['setFirmTaxExempt', (t) => t.setFirmTaxExempt(7, true), 'PATCH /api/v1/admin/firms/7/tax-exemption'],
  ['syncFirmAccounts', (t) => t.syncFirmAccounts(7), 'POST /api/v1/admin/firms/7/sync-accounts'],
  ['editFirmRole', (t) => t.editFirmRole(7, { ...edit, actions: [] }), 'POST /api/v1/admin/firms/7/access'],
  ['adminTransfer', (t) => t.adminTransfer(transfer, '11111111-1111-4111-8111-111111111111'), 'POST /api/v1/admin/transfers'],
  ['renameAccount', (t) => t.renameAccount(12, 'Savings'), 'PATCH /api/v1/admin/accounts/12/display-name'],
  ['changeAccountOwner', (t) => t.changeAccountOwner(12, 'Alex'), 'PATCH /api/v1/admin/accounts/12/owner'],
  ['archiveAccount', (t) => t.archiveAccount(12), 'POST /api/v1/admin/accounts/12/archive'],
  ['unarchiveAccount', (t) => t.unarchiveAccount(12), 'POST /api/v1/admin/accounts/12/unarchive'],
  ['setRateLimitOverride', (t) => t.setRateLimitOverride(PLAYER, '2.00', null), `PUT /api/v1/admin/rate-limit-overrides/${PLAYER}`],
  ['clearRateLimitOverride', (t) => t.clearRateLimitOverride(PLAYER), `DELETE /api/v1/admin/rate-limit-overrides/${PLAYER}`],
  ['setAccountRedirect', (t) => t.setAccountRedirect(PLAYER, redirect), `PUT /api/v1/admin/account-redirects/${PLAYER}`],
  ['deleteAccountRedirect', (t) => t.deleteAccountRedirect(PLAYER, 5), `DELETE /api/v1/admin/account-redirects/${PLAYER}?expectedAccountId=5`],
  ['retirePlayerName', (t) => t.retirePlayerName(PLAYER, retire), `POST /api/v1/admin/account-redirects/${PLAYER}/retire-player-name`],
  ['revokeApiKey', (t) => t.revokeApiKey(3), 'POST /api/v1/admin/api-keys/3/revoke'],
  ['rotateApiKey', (t) => t.rotateApiKey(3), 'POST /api/v1/admin/api-keys/3/rotate'],
  ['setKeyLimits', (t) => t.setKeyLimits('3', 1, '1.00', '2.00', 'Review'), 'POST /api/v1/admin/api-keys/3/limits'],
  ['createWebhook', (t) => t.createWebhook(webhook), 'POST /api/v1/admin/webhooks'],
  ['setWebhookActive for an owner', (t) => t.setWebhookActive(9, true, OWNER), `PATCH /api/v1/admin/webhooks/9/active?ownerUuid=${PLAYER}`],
  ['setWebhookUrl for an owner', (t) => t.setWebhookUrl(9, 'https://hooks.test/', OWNER), `PATCH /api/v1/admin/webhooks/9/url?ownerUuid=${PLAYER}`],
  ['setWebhookSecret for an owner', (t) => t.setWebhookSecret(9, 's', OWNER), `PATCH /api/v1/admin/webhooks/9/secret?ownerUuid=${PLAYER}`],
  ['deleteWebhook for an owner', (t) => t.deleteWebhook(9, OWNER), `DELETE /api/v1/admin/webhooks/9?ownerUuid=${PLAYER}`],
  ['setWebhookActive for any owner', (t) => t.setWebhookActive(9, false, 'any-owner'), 'PATCH /api/v1/admin/webhooks/9/active?anyOwner=true'],
  ['setWebhookUrl for any owner', (t) => t.setWebhookUrl(9, 'https://hooks.test/', 'any-owner'), 'PATCH /api/v1/admin/webhooks/9/url?anyOwner=true'],
  ['setWebhookSecret for any owner', (t) => t.setWebhookSecret(9, 's', 'any-owner'), 'PATCH /api/v1/admin/webhooks/9/secret?anyOwner=true'],
  ['deleteWebhook for any owner', (t) => t.deleteWebhook(9, 'any-owner'), 'DELETE /api/v1/admin/webhooks/9?anyOwner=true'],
  ['interveneDebit', (t) => t.interveneDebit('44', 'ACTIVE', 'HELD', 'Dispute'), 'POST /api/v1/admin/direct-debits/44'],
  ['decideDebit to approve', (t) => t.decideDebit('44', true), 'POST /api/v1/admin/direct-debits/44/decision?approve=true'],
  ['decideDebit to decline', (t) => t.decideDebit('44', false), 'POST /api/v1/admin/direct-debits/44/decision?approve=false'],
];

describe('the request each admin client function sends', () => {
  it.each(requests)('%s', async (_name, call, request) => {
    await call(await load());
    expect(sent()).toBe(request);
  });

  it('covers every client function the module exports', async () => {
    const treasury = await load();
    // TreasuryApiError is the error the client throws, not a client function.
    const exported = Object.entries(treasury)
      .filter(([name, value]) => typeof value === 'function' && !['treasuryAdminConfigured', 'adminHeaders', 'TreasuryApiError'].includes(name))
      .map(([name]) => name);
    const covered = new Set(requests.map(([name]) => name.split(' ')[0]));
    expect(exported.filter((name) => !covered.has(name))).toEqual([]);
  });

  it('lower-cases a player UUID and accepts the largest safe id', async () => {
    const treasury = await load();
    await treasury.clearRateLimitOverride(PLAYER.toUpperCase());
    expect(sent()).toBe(`DELETE /api/v1/admin/rate-limit-overrides/${PLAYER}`);
    fetchMock.mockClear();
    await treasury.archiveAccount(Number.MAX_SAFE_INTEGER);
    expect(sent()).toBe('POST /api/v1/admin/accounts/9007199254740991/archive');
    fetchMock.mockClear();
    await treasury.setKeyLimits('9223372036854775807', 1, '1.00', '2.00', 'Review');
    expect(sent()).toBe('POST /api/v1/admin/api-keys/9223372036854775807/limits');
  });
});

// A server action passes on whatever its caller posted, so the types above prove
// nothing at run time. Each of these must be refused before a request is made.
const notRowIds: unknown[] = [
  '1#', '1?x=', '1/../2/disband#', '7', '', ' 7', 1.5, 0, -1, Number.NaN, Number.POSITIVE_INFINITY, 2 ** 53,
  null, undefined, [7], { id: 7 }, true, 7n,
];
const notDecimalIds: unknown[] = ['1#', '1?x=', '1/../2/decision#', '01', '0', '', '-1', '1.0', '1'.repeat(20), 7, null, undefined, ['7']];
const notPlayers: unknown[] = [
  '.', '..', 'not-a-uuid', `${PLAYER}#`, `${PLAYER}/../${PLAYER}`, `${PLAYER}?x=`, PLAYER.replaceAll('-', ''), '', null, undefined, [PLAYER],
];
const notFlags: unknown[] = ['true', 'true&x=1', 1, 0, null, undefined];

const as = <T>(value: unknown) => value as T;
const rowIdCalls: [name: string, call: (t: Treasury, id: number) => Promise<unknown>][] = [
  ['disbandFirm', (t, id) => t.disbandFirm(id)],
  ['renameFirm', (t, id) => t.renameFirm(id, 'Acme')],
  ['updateFirmDetails', (t, id) => t.updateFirmDetails(id, { hqRegion: 'north' })],
  ['changeFirmProprietor', (t, id) => t.changeFirmProprietor(id, 'Alex')],
  ['releaseFirmName', (t, id) => t.releaseFirmName(id)],
  ['setFirmTaxExempt', (t, id) => t.setFirmTaxExempt(id, true)],
  ['syncFirmAccounts', (t, id) => t.syncFirmAccounts(id)],
  ['editFirmRole', (t, id) => t.editFirmRole(id, { ...edit, actions: [] })],
  ['renameAccount', (t, id) => t.renameAccount(id, 'Savings')],
  ['changeAccountOwner', (t, id) => t.changeAccountOwner(id, 'Alex')],
  ['archiveAccount', (t, id) => t.archiveAccount(id)],
  ['unarchiveAccount', (t, id) => t.unarchiveAccount(id)],
  ['deleteAccountRedirect', (t, id) => t.deleteAccountRedirect(PLAYER, id)],
  ['revokeApiKey', (t, id) => t.revokeApiKey(id)],
  ['rotateApiKey', (t, id) => t.rotateApiKey(id)],
  ['setWebhookActive for an owner', (t, id) => t.setWebhookActive(id, true, OWNER)],
  ['setWebhookUrl for an owner', (t, id) => t.setWebhookUrl(id, 'https://hooks.test/', OWNER)],
  ['setWebhookSecret for an owner', (t, id) => t.setWebhookSecret(id, 's', OWNER)],
  ['deleteWebhook for an owner', (t, id) => t.deleteWebhook(id, OWNER)],
  ['setWebhookActive for any owner', (t, id) => t.setWebhookActive(id, true, 'any-owner')],
  ['setWebhookUrl for any owner', (t, id) => t.setWebhookUrl(id, 'https://hooks.test/', 'any-owner')],
  ['setWebhookSecret for any owner', (t, id) => t.setWebhookSecret(id, 's', 'any-owner')],
  ['deleteWebhook for any owner', (t, id) => t.deleteWebhook(id, 'any-owner')],
];
const decimalIdCalls: [name: string, call: (t: Treasury, id: string) => Promise<unknown>][] = [
  ['interveneDebit', (t, id) => t.interveneDebit(id, 'ACTIVE', 'HELD', 'Dispute')],
  ['setKeyLimits', (t, id) => t.setKeyLimits(id, 1, '1.00', '2.00', 'Review')],
  ['decideDebit', (t, id) => t.decideDebit(id, true)],
];
const playerCalls: [name: string, call: (t: Treasury, player: string) => Promise<unknown>][] = [
  ['setRateLimitOverride', (t, player) => t.setRateLimitOverride(player, '2.00', null)],
  ['clearRateLimitOverride', (t, player) => t.clearRateLimitOverride(player)],
  ['setAccountRedirect', (t, player) => t.setAccountRedirect(player, redirect)],
  ['deleteAccountRedirect', (t, player) => t.deleteAccountRedirect(player, 5)],
  ['retirePlayerName', (t, player) => t.retirePlayerName(player, retire)],
  ['setWebhookActive', (t, player) => t.setWebhookActive(9, true, { ownerUuid: player })],
  ['setWebhookUrl', (t, player) => t.setWebhookUrl(9, 'https://hooks.test/', { ownerUuid: player })],
  ['setWebhookSecret', (t, player) => t.setWebhookSecret(9, 's', { ownerUuid: player })],
  ['deleteWebhook', (t, player) => t.deleteWebhook(9, { ownerUuid: player })],
];

describe('a value that is not what the endpoint takes is refused before any request', () => {
  async function refused<T>(call: (t: Treasury, value: T) => Promise<unknown>, values: unknown[], message: string) {
    const treasury = await load();
    for (const value of values) {
      const given = typeof value === 'string' ? JSON.stringify(value) : Array.isArray(value) ? `[${String(value)}]` : String(value);
      await expect(call(treasury, as<T>(value)), `given ${given}`).rejects.toThrow(message);
    }
    expect(fetchMock).not.toHaveBeenCalled();
  }

  it.each(rowIdCalls)('%s takes only a positive integer id', (_name, call) => refused(call, notRowIds, 'Invalid id.'));
  it.each(decimalIdCalls)('%s takes only a decimal id', (_name, call) => refused(call, notDecimalIds, 'Invalid id.'));
  it.each(playerCalls)('%s takes only a player UUID', (_name, call) => refused(call, notPlayers, 'Invalid player.'));

  it('a webhook change must say whose subscription it may touch', async () => {
    const treasury = await load();
    for (const scope of [undefined, null, {}, 'any', '', { ownerUuid: undefined }, { ownerUuid: null }]) {
      await expect(treasury.setWebhookActive(9, false, as(scope))).rejects.toThrow('Invalid player.');
      await expect(treasury.deleteWebhook(9, as(scope))).rejects.toThrow('Invalid player.');
    }
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('decideDebit takes only a boolean decision', () => refused((t, approve: boolean) => t.decideDebit('44', approve), notFlags, 'Invalid request.'));
});
