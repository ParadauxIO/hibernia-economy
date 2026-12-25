import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn(async () => ({ anon: true })) }));

async function load() {
  vi.resetModules();
  vi.stubEnv('TREASURY_API_BASE_URL', 'https://treasury.test/');
  vi.stubEnv('TREASURY_ADMIN_TOKEN', 'service-token');
  return import('@/lib/treasury');
}

const fetchMock = vi.fn();
beforeEach(() => vi.stubGlobal('fetch', fetchMock.mockReset()));
afterEach(() => {
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
});

const reply = (status: number, body: string, contentType = 'application/json') =>
  fetchMock.mockResolvedValue(new Response(body, { status, headers: { 'content-type': contentType } }));

describe('a failed Treasury admin request', () => {
  it('throws a TreasuryApiError with the API message, status and error code', async () => {
    const { TreasuryApiError, renameFirm } = await load();
    reply(409, JSON.stringify({ error: 'NAME_TAKEN', message: "A firm named 'Acme' already exists." }));
    const error = await renameFirm(1, 'Acme').catch((e: unknown) => e);
    expect(error).toBeInstanceOf(TreasuryApiError);
    expect(error).toBeInstanceOf(Error);
    expect(error).toMatchObject({ message: "A firm named 'Acme' already exists.", status: 409, code: 'NAME_TAKEN' });
  });

  it('keeps the message exactly as before when only an error code comes back', async () => {
    const { releaseFirmName } = await load();
    reply(409, JSON.stringify({ error: 'LIVE_ACCOUNTS' }));
    await expect(releaseFirmName(1)).rejects.toMatchObject({ message: 'LIVE_ACCOUNTS', status: 409, code: 'LIVE_ACCOUNTS' });
  });

  it('reports only the status for a non-JSON body, an empty body or a server error', async () => {
    const { releaseFirmName } = await load();
    reply(502, '<html>Bad gateway at 10.0.0.7</html>', 'text/html');
    await expect(releaseFirmName(1)).rejects.toMatchObject({ message: 'Treasury API request failed (502).', status: 502, code: null });
    reply(503, '');
    await expect(releaseFirmName(1)).rejects.toMatchObject({ message: 'Treasury API request failed (503).', status: 503, code: null });
    reply(500, JSON.stringify({ trace: 'at Foo.bar(Foo.java:1)' }));
    await expect(releaseFirmName(1)).rejects.toMatchObject({ message: 'Treasury API request failed (500).', status: 500, code: null });
    reply(500, JSON.stringify({ error: 'INTERNAL' }));
    await expect(releaseFirmName(1)).rejects.toMatchObject({ message: 'Treasury API request failed (500).', status: 500, code: null });
  });

  it('keeps the API message for any status when the body has its error shape', async () => {
    const { releaseFirmName } = await load();
    reply(503, JSON.stringify({ error: 'MAINTENANCE', message: 'Role editing is paused for maintenance.' }));
    await expect(releaseFirmName(1)).rejects.toMatchObject({ message: 'Role editing is paused for maintenance.', status: 503, code: 'MAINTENANCE' });
  });

  it('maps a timeout while reading the body, and gives a long-running call more time', async () => {
    const { renameFirm, disbandFirm } = await load();
    const late = () => ({ ok: true, status: 200, headers: new Headers(), json: async () => { throw Object.assign(new Error('aborted'), { name: 'TimeoutError' }); } });
    fetchMock.mockResolvedValue(late());
    await expect(renameFirm(1, 'Acme')).rejects.toThrow(/may have been applied/);
    const timeout = vi.spyOn(AbortSignal, 'timeout');
    await expect(disbandFirm(1)).rejects.toThrow(/may have been applied/);
    expect(timeout).toHaveBeenCalledWith(60_000);
    timeout.mockRestore();
  });

  it('gives up on a stalled API and says a write may have been applied', async () => {
    const { releaseFirmName } = await load();
    const timeout = vi.spyOn(AbortSignal, 'timeout');
    fetchMock.mockRejectedValue(Object.assign(new Error('The operation was aborted due to timeout'), { name: 'TimeoutError' }));
    await expect(releaseFirmName(1)).rejects.toThrow(/may have been applied/);
    expect(timeout).toHaveBeenCalledWith(15_000);
    expect((fetchMock.mock.calls[0]?.[1] as RequestInit).signal).toBeInstanceOf(AbortSignal);
    timeout.mockRestore();
  });

  it('leaves an unconfigured client a plain error', async () => {
    vi.resetModules();
    vi.stubEnv('TREASURY_API_BASE_URL', '');
    vi.stubEnv('TREASURY_ADMIN_TOKEN', '');
    const { TreasuryApiError, renameFirm } = await import('@/lib/treasury');
    const error = await renameFirm(1, 'Acme').catch((e: unknown) => e);
    expect(error).toBeInstanceOf(Error);
    expect(error).not.toBeInstanceOf(TreasuryApiError);
  });
});

describe('renameFirm', () => {
  const sentBody = () => JSON.parse((fetchMock.mock.calls[0]?.[1] as RequestInit).body as string);

  it('sends only the new name by default, as before', async () => {
    const { renameFirm } = await load();
    reply(200, JSON.stringify({ firmId: 1, displayName: 'Acme-Firm', archived: false }));
    await renameFirm(1, 'Acme-Firm');
    expect(sentBody()).toEqual({ newName: 'Acme-Firm' });
  });

  it('asks for the corporate account label rename when told to, and returns what the API reports', async () => {
    const { renameFirm } = await load();
    reply(200, JSON.stringify({ firmId: 1, displayName: 'Acme-Firm', archived: false, renamedAccountIds: [4] }));
    const result = await renameFirm(1, 'Acme-Firm', { renameCorporateAccount: true });
    expect(sentBody()).toEqual({ newName: 'Acme-Firm', renameCorporateAccount: true });
    expect(result.renamedAccountIds).toEqual([4]);
  });

  it('does not send the flag when it is false', async () => {
    const { renameFirm } = await load();
    reply(200, JSON.stringify({ firmId: 1, displayName: 'X', archived: false }));
    await renameFirm(1, 'Acme-Firm', { renameCorporateAccount: false });
    expect(sentBody()).toEqual({ newName: 'Acme-Firm' });
  });
});
