import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type * as AppsModule from '@/lib/treasuryApps';

const headerBag = vi.hoisted(() => ({ address: '203.0.113.9' as string | null }));
vi.mock('next/headers', () => ({
  headers: async () => ({ get: (name: string) => (name === 'x-envoy-external-address' ? headerBag.address : 'forged') }),
}));
vi.mock('@/lib/auth/viewer', () => ({
  getViewer: vi.fn().mockResolvedValue({ anon: false, minecraftUuid: '0b5a1c2d-3e4f-4a5b-8c6d-7e8f9a0b1c2d' }),
}));

type Apps = typeof AppsModule;
async function load(): Promise<Apps> {
  vi.resetModules();
  vi.stubEnv('TREASURY_API_BASE_URL', 'https://treasury.test/');
  vi.stubEnv('TREASURY_ADMIN_TOKEN', 'service-token');
  return import('@/lib/treasuryApps');
}

const fetchMock = vi.fn();
beforeEach(() => {
  headerBag.address = '203.0.113.9';
  fetchMock.mockReset().mockImplementation(async () => new Response('{}', { status: 200 }));
  vi.stubGlobal('fetch', fetchMock);
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
});

const APP = '1c6a2f00-0000-4000-8000-00000000000a';
const GRANT = '1c6a2f00-0000-4000-8000-00000000000b';
const fields = {
  name: 'Shop', description: 'd', permissions: ['balance.read' as const], permissionReason: 'r', returnUrl: null,
  websiteUrl: null, discordUrl: null, sourceUrl: null, supportContact: 's', discordHandle: 'h', backupContact: 'b', hostingProvider: 'p',
};
const D = '/api/v1/admin/developer';
const S = `/api/v1/admin/apps/${APP}`;

const requests: [name: string, call: (t: Apps) => Promise<unknown>, request: string][] = [
  ['createDeveloperApp', (t) => t.createDeveloperApp(fields), `POST ${D}/apps`],
  ['saveAppDraft', (t) => t.saveAppDraft(APP, fields), `PUT ${D}/apps/${APP}/draft`],
  ['submitApp', (t) => t.submitApp(APP, 1), `POST ${D}/apps/${APP}/submit`],
  ['deleteDeveloperApp', (t) => t.deleteDeveloperApp(APP), `DELETE ${D}/apps/${APP}`],
  ['createAppCredential', (t) => t.createAppCredential(APP), `POST ${D}/apps/${APP}/credentials`],
  ['revokeAppCredential', (t) => t.revokeAppCredential(APP, 4), `DELETE ${D}/apps/${APP}/credentials/4`],
  ['addAppAddress', (t) => t.addAppAddress(APP, { cidr: '203.0.113.0/24' }), `POST ${D}/apps/${APP}/addresses`],
  ['removeAppAddress', (t) => t.removeAppAddress(APP, 5), `DELETE ${D}/apps/${APP}/addresses/5`],
  ['addAppDomain', (t) => t.addAppDomain(APP, 'shop.example.com'), `POST ${D}/apps/${APP}/domains`],
  ['verifyAppDomain', (t) => t.verifyAppDomain(APP, 'shop.example.com'), `POST ${D}/apps/${APP}/domains/shop.example.com/verify`],
  ['setAppWebhook', (t) => t.setAppWebhook(APP, { targetUrl: 'https://h.test/', active: true }), `PUT ${D}/apps/${APP}/webhook`],
  ['rotateAppWebhookSecret', (t) => t.rotateAppWebhookSecret(APP), `POST ${D}/apps/${APP}/webhook/secret`],
  ['deleteAppWebhook', (t) => t.deleteAppWebhook(APP), `DELETE ${D}/apps/${APP}/webhook`],
  ['testAppWebhook', (t) => t.testAppWebhook(APP), `POST ${D}/apps/${APP}/webhook/test`],
  ['decideConnect', (t) => t.decideConnect(APP, { decision: 'decline', accountId: 1, versionId: 1 }), `POST ${D}/connect/${APP}`],
  ['lowerGrantLimits', (t) => t.lowerGrantLimits(GRANT, '1.00', '2.00'), `PATCH ${D}/grants/${GRANT}`],
  ['revokeAppGrant', (t) => t.revokeAppGrant(GRANT), `POST ${D}/grants/${GRANT}/revoke`],
  ['issuePlayerKey', (t) => t.issuePlayerKey({ type: 'PERSONAL' }), `POST ${D}/keys`],
  ['reissuePlayerKey', (t) => t.reissuePlayerKey(7), `POST ${D}/keys/7/reissue`],
  ['revokePlayerKey', (t) => t.revokePlayerKey(7), `POST ${D}/keys/7/revoke`],
  ['labelPlayerKey', (t) => t.labelPlayerKey(7, 'x'), `PATCH ${D}/keys/7`],
  ['decideAppVersion', (t) => t.decideAppVersion(APP, 3, { decision: 'APPROVE' }), `POST ${S}/versions/3/decision`],
  ['suspendApp', (t) => t.suspendApp(APP, 'r'), `POST ${S}/suspend`],
  ['resumeApp', (t) => t.resumeApp(APP, 'r'), `POST ${S}/resume`],
  ['setAddressExemption', (t) => t.setAddressExemption(APP, 'r'), `PUT ${S}/address-exemption`],
  ['clearAddressExemption', (t) => t.clearAddressExemption(APP, 'r'), `DELETE ${S}/address-exemption`],
];

describe('developer app client', () => {
  it.each(requests)('%s', async (_name, call, request) => {
    await call(await load());
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(`${init.method} ${new URL(url).pathname}`).toBe(request);
    expect(init.headers).toMatchObject({
      authorization: 'Bearer service-token',
      'X-Acting-Player': '0b5a1c2d-3e4f-4a5b-8c6d-7e8f9a0b1c2d',
      'X-Acting-Player-Address': '203.0.113.9',
    });
  });

  it('covers every client function', async () => {
    const exported = Object.entries(await load()).filter(([, v]) => typeof v === 'function').map(([n]) => n);
    expect(exported.filter((n) => !requests.some(([name]) => name === n))).toEqual([]);
  });

  it('sends no address when the gateway supplied none', async () => {
    headerBag.address = null;
    await (await load()).revokeAppGrant(GRANT);
    expect((fetchMock.mock.calls[0]?.[1] as RequestInit).headers).not.toHaveProperty('X-Acting-Player-Address');
  });

  it('refuses ids and hosts that could change the endpoint, before any request', async () => {
    const t = await load();
    for (const bad of ['..', '1', `${APP}/../x`, `${APP}?x=`, '', null, 5]) {
      await expect(t.deleteDeveloperApp(bad as string)).rejects.toThrow('Invalid id.');
      await expect(t.revokeAppGrant(bad as string)).rejects.toThrow('Invalid id.');
    }
    for (const bad of ['..', 'a/b', 'a.com/../x', 'a.com?x=1', 'a.com#', 'localhost', '', null]) {
      await expect(t.verifyAppDomain(APP, bad as string)).rejects.toThrow('Invalid host.');
    }
    await expect(t.revokePlayerKey('7/..' as unknown as number)).rejects.toThrow('Invalid id.');
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('accepts an empty body when a webhook is only updated', async () => {
    fetchMock.mockImplementation(async () => new Response(null, { status: 204 }));
    await expect((await load()).setAppWebhook(APP, { targetUrl: 'https://h.test/', active: false })).resolves.toEqual({});
  });
});
