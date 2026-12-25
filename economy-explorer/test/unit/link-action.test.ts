import { beforeEach, describe, expect, it, vi } from 'vitest';

const mocks = vi.hoisted(() => ({
  viewer: vi.fn(), auth: vi.fn(), limit: vi.fn(), ready: vi.fn(),
  insert: vi.fn(), expired: vi.fn(), forSub: vi.fn(), order: [] as string[],
}));
vi.mock('next/cache', () => ({ revalidatePath: vi.fn() }));
vi.mock('@/lib/auth/viewer', () => ({ getViewer: mocks.viewer }));
vi.mock('@/lib/auth/authjs', () => ({ auth: mocks.auth }));
vi.mock('@/lib/redis', () => ({ waitForRedisReady: mocks.ready }));
vi.mock('@/lib/requestRateLimit', () => ({ checkAccountRateLimit: mocks.limit }));
vi.mock('@/lib/sql/link', () => ({
  insertLinkCode: mocks.insert, deleteExpiredLinkCodes: mocks.expired, deleteLinkCodesForSub: mocks.forSub,
}));
import { linkStart } from '@/lib/actions/link';

beforeEach(() => {
  vi.resetAllMocks(); mocks.order.length = 0;
  mocks.viewer.mockResolvedValue({ anon: false, keycloakSub: 'sub-1', minecraftName: null, linked: false });
  mocks.auth.mockResolvedValue({ username: 'webuser' });
  mocks.ready.mockResolvedValue(undefined);
  mocks.limit.mockResolvedValue(null);
  mocks.forSub.mockImplementation(async () => { mocks.order.push('invalidate'); });
  mocks.insert.mockImplementation(async () => { mocks.order.push('insert'); });
});

describe('linkStart', () => {
  it('stores the web username and invalidates the login earlier codes before inserting', async () => {
    const result = await linkStart();
    expect(result.ok).toBe(true);
    expect(mocks.forSub).toHaveBeenCalledWith('sub-1');
    expect(mocks.insert).toHaveBeenCalledWith(expect.objectContaining({ sub: 'sub-1', webUsername: 'webuser' }));
    expect(mocks.order).toEqual(['invalidate', 'insert']);
  });

  it('a second code replaces the first for the same login', async () => {
    await linkStart();
    await linkStart();
    expect(mocks.forSub).toHaveBeenCalledTimes(2);
    expect(mocks.order).toEqual(['invalidate', 'insert', 'invalidate', 'insert']);
  });

  it('rate limits per web login and creates nothing over the limit', async () => {
    mocks.limit.mockResolvedValue({ status: 429, retryAfter: 30 });
    const result = await linkStart();
    expect(result.ok).toBe(false);
    expect(mocks.limit).toHaveBeenCalledWith('link-start:sub-1', { limit: '5' });
    expect(mocks.insert).not.toHaveBeenCalled();
    expect(mocks.forSub).not.toHaveBeenCalled();
  });

  it('creates nothing when the limiter store is unavailable', async () => {
    mocks.limit.mockResolvedValue({ status: 503, retryAfter: 60 });
    expect((await linkStart()).ok).toBe(false);
    expect(mocks.insert).not.toHaveBeenCalled();
  });

  it('still creates a code for a session that has no username', async () => {
    mocks.auth.mockResolvedValue({});
    expect((await linkStart()).ok).toBe(true);
    expect(mocks.insert).toHaveBeenCalledWith(expect.objectContaining({ webUsername: null }));
  });
});

describe('linkStart storage failures', () => {
  it('returns a fixed message and does not echo the database error after repeated insert failures', async () => {
    vi.spyOn(console, 'error').mockImplementation(() => {});
    mocks.insert.mockRejectedValue(new Error("Duplicate entry 'X' for key 'PRIMARY' (explorer_link_code)"));
    const result = await linkStart();
    expect(result).toEqual({ ok: false, error: 'Failed to generate a code.' });
    expect(mocks.insert).toHaveBeenCalledTimes(5);
  });

  it.each([
    [{ anon: true }, /signed in/],
    [{ anon: false, identityUnavailable: true }, /unavailable/],
    [{ anon: false, linked: true }, undefined],
  ])('returns early for %j without creating a code', async (viewer, error) => {
    mocks.viewer.mockResolvedValue({ keycloakSub: 'sub-1', ...viewer });
    const result = await linkStart();
    if (error) expect(result.error).toMatch(error); else expect(result.alreadyLinked).toBe(true);
    expect(mocks.insert).not.toHaveBeenCalled();
  });
});
