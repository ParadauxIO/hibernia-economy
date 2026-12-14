import { describe, expect, it, vi } from 'vitest';
const shared = vi.hoisted(() => ({ store: null as unknown, ready: vi.fn(async () => {}) }));
vi.mock('@/lib/redis', () => ({ redis: () => shared.store, tenantKey: (k: string) => `t:${k}`, waitForRedisReady: shared.ready }));
import { claimUnfurlCard } from '@/lib/unfurlBudget';

/** Runs the budget script's semantics against an in-memory set. */
function fakeStore() {
  const sets = new Map<string, Set<string>>();
  const ttl = new Map<string, number>();
  const store = {
    eval: vi.fn(async (_script: string, _keys: number, ...args: (string | number)[]) => {
      const [key, member, limit, window] = args as [string, string, number, number];
      const set = sets.get(key) ?? new Set<string>();
      sets.set(key, set);
      if (set.has(member)) return [1, set.size];
      if (set.size >= limit) return [0, set.size];
      set.add(member);
      if (!ttl.has(key)) ttl.set(key, window);
      return [2, set.size];
    }),
  };
  return { store, sets, ttl };
}

describe('claimUnfurlCard', () => {
  it('caps distinct pages per day, while repeats of a carded page stay free', async () => {
    const { store, ttl } = fakeStore();
    const claim = (page: string) => claimUnfurlCard(page, { limit: '2', store });
    expect(await claim('/players/Alice')).toEqual({ allowed: true, outcome: 'new', used: 1, limit: 2 });
    expect(await claim('/players/Bob')).toEqual({ allowed: true, outcome: 'new', used: 2, limit: 2 });
    expect(await claim('/players/Carol')).toEqual({ allowed: false, outcome: 'exhausted', used: 2, limit: 2 });
    expect(await claim('/players/Alice')).toEqual({ allowed: true, outcome: 'repeat', used: 2, limit: 2 });
    expect(store.eval.mock.calls[0]?.[2]).toBe('t:unfurl-cards');
    // The member is a hash, so Redis never holds the browsing list in clear.
    expect(store.eval.mock.calls[0]?.[3]).toMatch(/^[0-9a-f]{64}$/);
    expect([...ttl.values()]).toEqual([86_400_000]);
  });

  it.each([
    ['no Redis', { store: null }],
    ['an invalid limit', { limit: '0', store: fakeStore().store }],
    ['a non-numeric limit', { limit: 'lots', store: fakeStore().store }],
    ['a failing store', { store: { eval: async () => { throw new Error('down'); } } }],
    ['a malformed reply', { store: { eval: async () => 1 } }],
    ['an unknown outcome', { store: { eval: async () => [7, 1] } }],
  ])('fails closed with %s', async (_, options) => {
    expect(await claimUnfurlCard('/players/Alice', options)).toMatchObject({ allowed: false, outcome: 'unavailable', used: null });
  });

  it('waits for the shared client to connect before the first claim', async () => {
    // Like ioredis with enableOfflineQueue off: commands fail until connected.
    let connected = false;
    const { store } = fakeStore();
    const eval_ = store.eval;
    shared.store = { eval: (...args: Parameters<typeof eval_>) => (connected ? eval_(...args) : Promise.reject(new Error('Stream not writeable'))) };
    shared.ready.mockImplementationOnce(async () => { connected = true; });
    try {
      expect(await claimUnfurlCard('/players/Alice', { limit: '2' })).toMatchObject({ allowed: true, outcome: 'new' });
      expect(shared.ready).toHaveBeenCalledOnce();
    } finally {
      shared.store = null;
    }
  });

  it('fails closed when the shared client never connects', async () => {
    shared.store = fakeStore().store;
    shared.ready.mockRejectedValueOnce(new Error('Redis unavailable'));
    try {
      expect(await claimUnfurlCard('/players/Alice', { limit: '2' })).toMatchObject({ allowed: false, outcome: 'unavailable' });
    } finally {
      shared.store = null;
    }
  });

  it('fails closed when the store hangs', async () => {
    vi.useFakeTimers();
    try {
      const pending = claimUnfurlCard('/players/Alice', { store: { eval: () => new Promise(() => {}) } });
      await vi.advanceTimersByTimeAsync(2000);
      expect(await pending).toMatchObject({ allowed: false, outcome: 'unavailable' });
    } finally {
      vi.useRealTimers();
    }
  });
});
