import 'server-only';
import { randomUUID } from 'node:crypto';
import { redis, tenantKey } from '@/lib/redis';

// Per-viewer cap on exports running at the same time, counted in Redis so it
// holds across pods. Without Redis (local dev) or when Redis errors, a per-pod
// in-memory counter applies the same cap, the same way the start-rate limit
// falls back (rateLimit.ts): an export is never refused because Redis is down,
// and never uncapped either.
//
// Each run holds its own lease: one member per run id in a set scored by the
// lease's expiry. A run that is never released (a crashed pod, a lost reply)
// drops out when its own lease ends; a later attempt, granted or refused,
// does not extend anyone else's lease.

export const MAX_CONCURRENT_EXPORTS = 2;
export const RUN_LEASE_MS = 10 * 60_000;

/** The runs holding a lease per key. */
export interface RunStore {
  /**
   * Drop expired leases, then add `runId` with a lease of `leaseMs`. When that
   * would exceed `limit` the run is removed again and false is returned.
   */
  acquire(key: string, runId: string, limit: number, leaseMs: number): Promise<boolean>;
  /** Remove this run's lease. */
  release(key: string, runId: string): Promise<void>;
}

export function memoryRunStore(now: () => number = Date.now): RunStore & { size(): number } {
  const runs = new Map<string, Map<string, number>>();
  return {
    async acquire(key, runId, limit, leaseMs) {
      const t = now();
      const set = runs.get(key) ?? new Map<string, number>();
      for (const [id, expires] of set) if (expires <= t) set.delete(id);
      if (set.size >= limit) {
        if (set.size === 0) runs.delete(key);
        return false;
      }
      set.set(runId, t + leaseMs);
      runs.set(key, set);
      return true;
    },
    async release(key, runId) {
      const set = runs.get(key);
      if (!set) return;
      set.delete(runId);
      if (set.size === 0) runs.delete(key);
    },
    size: () => runs.size,
  };
}

// KEYS[1] runs; ARGV: now, expiry of this lease, run id, limit.
const ACQUIRE_LUA = `
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[1])
redis.call('ZADD', KEYS[1], ARGV[2], ARGV[3])
if redis.call('ZCARD', KEYS[1]) > tonumber(ARGV[4]) then
  redis.call('ZREM', KEYS[1], ARGV[3])
  return 0
end
redis.call('PEXPIREAT', KEYS[1], ARGV[2])
return 1`;

export function redisRunStore(): RunStore | null {
  const r = redis();
  if (!r) return null;
  return {
    async acquire(key, runId, limit, leaseMs) {
      const now = Date.now();
      const res = await r.eval(ACQUIRE_LUA, 1, key, now, now + leaseMs, runId, limit);
      if (res !== 0 && res !== 1) throw new Error('export runs: unexpected acquire reply');
      return res === 1;
    },
    async release(key, runId) {
      await r.zrem(key, runId);
    },
  };
}

const fallback = memoryRunStore();

export interface ExportRun {
  allowed: boolean;
  /** Give the slot back. Safe to call more than once; never throws. */
  release: () => Promise<void>;
}

/**
 * Take a running-export slot for `viewerKey`. When the viewer already has
 * `limit` exports running the slot is not held and `allowed` is false.
 */
export async function acquireExportRun(
  viewerKey: string,
  opts: { limit?: number; leaseMs?: number; store?: RunStore | null } = {},
): Promise<ExportRun> {
  const limit = opts.limit ?? MAX_CONCURRENT_EXPORTS;
  const leaseMs = opts.leaseMs ?? RUN_LEASE_MS;
  const key = tenantKey(`export-runs:${viewerKey}`);
  const runId = randomUUID();
  let store: RunStore = (opts.store === undefined ? redisRunStore() : opts.store) ?? fallback;
  let granted: boolean;
  try {
    granted = await store.acquire(key, runId, limit, leaseMs);
  } catch {
    // A failed Redis call may or may not have added the lease; it expires on its own.
    store = fallback;
    granted = await store.acquire(key, runId, limit, leaseMs);
  }
  if (!granted) return { allowed: false, release: async () => {} };

  let held = true;
  const release = async () => {
    if (!held) return;
    held = false;
    try {
      await store.release(key, runId);
    } catch {
      // The lease expires on its own; a failed release must not break the stream.
    }
  };
  return { allowed: true, release };
}
