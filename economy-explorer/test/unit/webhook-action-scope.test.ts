import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createWebhookAction, deleteWebhookAction, rotateWebhookSecretAction, setWebhookActiveAction, setWebhookUrlAction } from '@/lib/actions/webhooks';
import { getViewer } from '@/lib/auth/viewer';

const boundary = vi.hoisted(() => ({
  createWebhook: vi.fn(),
  setWebhookActive: vi.fn(),
  setWebhookUrl: vi.fn(),
  setWebhookSecret: vi.fn(),
  deleteWebhook: vi.fn(),
  findAccountsForPlayer: vi.fn(),
  hasFirmAction: vi.fn(),
  auditView: vi.fn(),
  revalidatePath: vi.fn(),
}));
vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('@/lib/treasury', () => ({
  createWebhook: boundary.createWebhook,
  setWebhookActive: boundary.setWebhookActive,
  setWebhookUrl: boundary.setWebhookUrl,
  setWebhookSecret: boundary.setWebhookSecret,
  deleteWebhook: boundary.deleteWebhook,
}));
vi.mock('@/lib/sql/me', () => ({ findAccountsForPlayer: boundary.findAccountsForPlayer }));
vi.mock('@/lib/sql/firmAccess', () => ({ hasFirmAction: boundary.hasFirmAction }));
vi.mock('@/lib/sql/firm', () => ({
  hasFirmFinancialAccess: vi.fn(),
  findFirmByDisplayName: vi.fn(), findFirmById: vi.fn(), isFirmMember: vi.fn(),
}));
vi.mock('@/lib/sql/ledger', () => ({
  findAccount: vi.fn(), canReadAccount: vi.fn(), findTransactionAccountIds: vi.fn(),
}));
vi.mock('@/lib/sql/admin', () => ({ findAdminWebhook: vi.fn() }));
vi.mock('@/lib/audit', () => ({ auditView: boundary.auditView }));
vi.mock('next/cache', () => ({ revalidatePath: boundary.revalidatePath }));
// URL validation is independent of scope authorization, and already covered by
// ssrf.test.ts. No network or database is needed to exercise this real action.
vi.mock('@/lib/util/ssrf', () => ({ assertPublicHttpsUrl: vi.fn() }));

const uuid = '00000000-0000-0000-0000-00000000a1ce';
const other = '00000000-0000-0000-0000-000000000b0b';
const url = 'https://hooks.example.test/events';

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getViewer).mockResolvedValue({
    anon: false, linked: true, keycloakSub: 'alice', minecraftUuid: uuid,
    minecraftName: 'Alice', role: 'player', capabilities: ['player'], permissions: ['webhooks.manage'],
  });
});

describe('createWebhookAction resource scope', () => {
  it('rejects a client-supplied firm without webhook access, with no subscription or secret', async () => {
    boundary.hasFirmAction.mockResolvedValue(false);
    const result = await createWebhookAction({ scope: 'firm', firmId: 73, url });

    expect(result).toEqual({ ok: false, error: 'You do not have webhook access to that firm.' });
    expect(result).not.toHaveProperty('secret');
    expect(boundary.hasFirmAction).toHaveBeenCalledExactlyOnceWith(73, uuid, 'webhook.manage');
    expect(boundary.createWebhook).not.toHaveBeenCalled();
    expect(boundary.findAccountsForPlayer).not.toHaveBeenCalled();
    expect(boundary.auditView).not.toHaveBeenCalled();
    expect(boundary.revalidatePath).not.toHaveBeenCalled();
  });

  it('creates a firm subscription for a permitted ordinary player using their authenticated identity', async () => {
    boundary.hasFirmAction.mockResolvedValue(true);
    // Extra client fields cannot override the server-derived owner or scope.
    const input = { scope: 'firm' as const, firmId: 73, url, ownerUuid: other, accountId: 999 };
    const result = await createWebhookAction(input);

    expect(result).toEqual({ ok: true, secret: expect.stringMatching(/^[0-9a-f]{64}$/) });
    expect(boundary.hasFirmAction).toHaveBeenCalledExactlyOnceWith(73, uuid, 'webhook.manage');
    expect(boundary.createWebhook).toHaveBeenCalledExactlyOnceWith({
      ownerUuid: uuid, keyType: 'BUSINESS', accountId: null, firmId: 73, targetUrl: url, secret: result.secret,
    });
    expect(boundary.findAccountsForPlayer).not.toHaveBeenCalled();
    expect(JSON.stringify(boundary.auditView.mock.calls)).not.toContain(result.secret!);
  });

  it('selects only the authenticated player’s personal account, ignoring client account/owner/firm fields', async () => {
    boundary.findAccountsForPlayer.mockResolvedValue([
      { account_id: 90, account_type: 'PERSONAL', owner_uuid: other },
      { account_id: 91, account_type: 'BUSINESS', owner_uuid: uuid },
      { account_id: 12, account_type: 'PERSONAL', owner_uuid: uuid },
    ]);
    const input = { scope: 'account' as const, url, accountId: 999, ownerUuid: other, firmId: 73 };
    const result = await createWebhookAction(input);

    expect(result).toEqual({ ok: true, secret: expect.stringMatching(/^[0-9a-f]{64}$/) });
    expect(boundary.findAccountsForPlayer).toHaveBeenCalledExactlyOnceWith(uuid);
    expect(boundary.createWebhook).toHaveBeenCalledExactlyOnceWith({
      ownerUuid: uuid, keyType: 'PERSONAL', accountId: 12, firmId: null, targetUrl: url, secret: result.secret,
    });
    expect(boundary.hasFirmAction).not.toHaveBeenCalled();
  });

  it('refuses an account subscription when none of the returned accounts is the player’s personal account', async () => {
    boundary.findAccountsForPlayer.mockResolvedValue([
      { account_id: 90, account_type: 'PERSONAL', owner_uuid: other },
      { account_id: 91, account_type: 'BUSINESS', owner_uuid: uuid },
    ]);
    expect(await createWebhookAction({ scope: 'account', url })).toEqual({ ok: false, error: 'You have no personal account.' });
    expect(boundary.createWebhook).not.toHaveBeenCalled();
    expect(boundary.auditView).not.toHaveBeenCalled();
    expect(boundary.revalidatePath).not.toHaveBeenCalled();
  });
});

describe('own-webhook actions name the signed-in player as the owner', () => {
  beforeEach(() => {
    for (const write of [boundary.setWebhookActive, boundary.setWebhookUrl, boundary.setWebhookSecret, boundary.deleteWebhook]) {
      write.mockResolvedValue({ affected: 1 });
    }
  });

  it('activates and deactivates with the caller as owner', async () => {
    expect(await setWebhookActiveAction(5, true)).toEqual({ ok: true });
    expect(boundary.setWebhookActive).toHaveBeenCalledExactlyOnceWith(5, true, { ownerUuid: uuid });
  });

  it('updates the URL with the caller as owner', async () => {
    expect(await setWebhookUrlAction(5, ` ${url} `)).toEqual({ ok: true });
    expect(boundary.setWebhookUrl).toHaveBeenCalledExactlyOnceWith(5, url, { ownerUuid: uuid });
  });

  it('rotates the secret with the caller as owner and returns the new secret once', async () => {
    const result = await rotateWebhookSecretAction(5);
    expect(result).toEqual({ ok: true, secret: expect.stringMatching(/^[0-9a-f]{64}$/) });
    expect(boundary.setWebhookSecret).toHaveBeenCalledExactlyOnceWith(5, result.secret, { ownerUuid: uuid });
    expect(JSON.stringify(boundary.auditView.mock.calls)).not.toContain(result.secret!);
  });

  it('deletes with the caller as owner', async () => {
    expect(await deleteWebhookAction(5)).toEqual({ ok: true });
    expect(boundary.deleteWebhook).toHaveBeenCalledExactlyOnceWith(5, { ownerUuid: uuid });
  });

  it('takes no owner from the client: extra arguments never reach the REST client', async () => {
    const actions = setWebhookActiveAction as unknown as (...args: unknown[]) => Promise<unknown>;
    await actions(5, true, { ownerUuid: other }, 'any-owner');
    expect(boundary.setWebhookActive).toHaveBeenCalledExactlyOnceWith(5, true, { ownerUuid: uuid });
  });

  it('reports a webhook the REST API did not change as not found, with no audit or revalidation', async () => {
    boundary.deleteWebhook.mockResolvedValue({ affected: 0 });
    expect(await deleteWebhookAction(5)).toEqual({ ok: false, error: 'Webhook not found.' });
    expect(boundary.auditView).not.toHaveBeenCalled();
    expect(boundary.revalidatePath).not.toHaveBeenCalled();
  });

  it('refuses a viewer who is not linked before any REST call', async () => {
    vi.mocked(getViewer).mockResolvedValue({
      anon: false, linked: false, keycloakSub: 'alice', minecraftUuid: null,
      minecraftName: null, role: 'player', capabilities: ['player'], permissions: ['webhooks.manage'],
    } as never);
    await expect(deleteWebhookAction(5)).rejects.toThrow();
    expect(boundary.deleteWebhook).not.toHaveBeenCalled();
  });

  it.each([0, -1, 1.5, '5', '5/../6', null, undefined, [5], { id: 5 }, Number.NaN])('refuses the id %j without a REST call', async (bad) => {
    const id = bad as number;
    for (const result of [await setWebhookActiveAction(id, true), await setWebhookUrlAction(id, url), await rotateWebhookSecretAction(id), await deleteWebhookAction(id)]) {
      expect(result).toEqual({ ok: false, error: 'Invalid request.' });
    }
    for (const write of [boundary.setWebhookActive, boundary.setWebhookUrl, boundary.setWebhookSecret, boundary.deleteWebhook]) {
      expect(write).not.toHaveBeenCalled();
    }
  });
});
