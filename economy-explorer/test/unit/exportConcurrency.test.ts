import { describe, expect, it, vi } from 'vitest';
import { MAX_CONCURRENT_EXPORTS, acquireExportRun, memoryRunStore, type RunStore } from '@/lib/export/concurrency';
import { exportStream } from '@/lib/export/stream';
import type { ExportDefinition } from '@/lib/export/registry';
import type { AnyTable, TableState } from '@/lib/tables/core';

describe('acquireExportRun', () => {
  it('allows two running exports per viewer, refuses a third, and frees a slot on release', async () => {
    const store = memoryRunStore();
    expect(MAX_CONCURRENT_EXPORTS).toBe(2);
    const a = await acquireExportRun('alice', { store });
    const b = await acquireExportRun('alice', { store });
    const c = await acquireExportRun('alice', { store });
    expect([a.allowed, b.allowed, c.allowed]).toEqual([true, true, false]);

    // The refused attempt holds nothing, so releasing it again changes nothing.
    await c.release();
    expect((await acquireExportRun('alice', { store })).allowed).toBe(false);

    await a.release();
    const d = await acquireExportRun('alice', { store });
    expect(d.allowed).toBe(true);
  });

  it('counts each viewer separately', async () => {
    const store = memoryRunStore();
    await acquireExportRun('alice', { store });
    await acquireExportRun('alice', { store });
    expect((await acquireExportRun('bob', { store })).allowed).toBe(true);
  });

  it('releases a slot once, however often release is called', async () => {
    const store = memoryRunStore();
    const a = await acquireExportRun('alice', { store });
    const b = await acquireExportRun('alice', { store });
    await a.release();
    await a.release();
    await a.release();
    expect((await acquireExportRun('alice', { store })).allowed).toBe(true);
    expect((await acquireExportRun('alice', { store })).allowed).toBe(false);
    await b.release();
  });

  it('forgets a viewer once every run is released', async () => {
    const store = memoryRunStore();
    const a = await acquireExportRun('alice', { store });
    await a.release();
    expect(store.size()).toBe(0);
  });

  it('clears a stuck count when its lease ends, even with refused retries in between', async () => {
    let now = 1_000;
    const store = memoryRunStore(() => now);
    const opts = { store, leaseMs: 5_000 };
    await acquireExportRun('alice', opts);
    await acquireExportRun('alice', opts);
    for (let i = 0; i < 4; i++) {
      now += 1_000;
      expect((await acquireExportRun('alice', opts)).allowed).toBe(false);
    }
    now = 1_000 + 5_000;
    expect((await acquireExportRun('alice', opts)).allowed).toBe(true);
  });

  it('does not extend other runs\' leases when an attempt is refused', async () => {
    let now = 0;
    const store = memoryRunStore(() => now);
    const opts = { store, leaseMs: 10_000 };
    await acquireExportRun('alice', opts);
    now = 4_000;
    await acquireExportRun('alice', opts);
    now = 9_000;
    expect((await acquireExportRun('alice', opts)).allowed).toBe(false);
    // The first run's lease ended at 10 000; the refused attempt at 9 000 did not move it.
    now = 10_000;
    expect((await acquireExportRun('alice', opts)).allowed).toBe(true);
    expect((await acquireExportRun('alice', opts)).allowed).toBe(false);
  });

  it('keys the counter on the tenant and the viewer, with one lease per run', async () => {
    const calls: Array<[string, string]> = [];
    const store: RunStore = {
      acquire: async (key, runId) => { calls.push([key, runId]); return true; },
      release: async () => {},
    };
    await acquireExportRun('sub-1', { store });
    await acquireExportRun('sub-1', { store });
    expect(calls.map((c) => c[0])).toEqual(['ee:default:export-runs:sub-1', 'ee:default:export-runs:sub-1']);
    expect(calls[0]![1]).not.toBe(calls[1]![1]);
  });

  it('releases only its own run', async () => {
    const released: string[] = [];
    const ids: string[] = [];
    const store: RunStore = {
      acquire: async (_k, runId) => { ids.push(runId); return true; },
      release: async (_k, runId) => { released.push(runId); },
    };
    await acquireExportRun('sub-1', { store });
    const second = await acquireExportRun('sub-1', { store });
    await second.release();
    expect(released).toEqual([ids[1]]);
  });

  it('applies the same cap from a local counter when Redis fails, and releases to the store it used', async () => {
    const released: string[] = [];
    const broken: RunStore = {
      acquire: async () => { throw new Error('redis down'); },
      release: async (key) => { released.push(key); },
    };
    const runs = [];
    for (let i = 0; i < 3; i++) runs.push(await acquireExportRun('erin-fallback', { store: broken }));
    expect(runs.map((r) => r.allowed)).toEqual([true, true, false]);
    for (const r of runs) await r.release();
    expect(released).toEqual([]); // released locally, not to the broken store
    expect((await acquireExportRun('erin-fallback', { store: broken })).allowed).toBe(true);
  });

  it('does not fail an export when Redis cannot take the release', async () => {
    const flaky: RunStore = { acquire: async () => true, release: async () => { throw new Error('redis down'); } };
    const run = await acquireExportRun('frank', { store: flaky });
    await expect(run.release()).resolves.toBeUndefined();
  });
});

describe('exportStream onClose', () => {
  const table = { pagination: 'offset' } as unknown as AnyTable;
  const state = { page: 1, limit: 50, cursor: null } as unknown as TableState<AnyTable>;
  const viewer = { anon: false } as never;
  const columns = [{ key: 'n', header: 'N', value: (r: number) => r }];

  function stream(rows: ExportDefinition<AnyTable, number, number>['rows'], onClose: () => void, onError: () => void = () => {}) {
    return exportStream({
      def: { id: 'nums', title: 'Nums', table, columns, authorize: () => true, rows },
      state,
      format: 'csv',
      scope: 'all',
      ctx: { viewer },
      batchSize: 2,
      onClose,
      onError,
    });
  }

  async function drain(s: ReadableStream<Uint8Array>): Promise<void> {
    const reader = s.getReader();
    for (;;) if ((await reader.read()).done) return;
  }

  it('closes once when the export finishes', async () => {
    let closed = 0;
    const s = stream(async (_s, cursor) => (cursor === null ? { rows: [1, 2], next: 2 } : { rows: [3], next: null }), () => closed++);
    await drain(s);
    expect(closed).toBe(1);
  });

  it('closes once when a batch fails', async () => {
    let closed = 0;
    let errors = 0;
    const s = stream(async () => { throw new Error('db down'); }, () => closed++, () => errors++);
    await expect(drain(s)).rejects.toThrow('db down');
    expect(errors).toBe(1);
    expect(closed).toBe(1);
  });

  it('closes at once when the reader cancels with no batch running', async () => {
    let closed = 0;
    const s = stream(async () => ({ rows: [1, 2], next: 2 }), () => closed++);
    const reader = s.getReader();
    await reader.read();
    await reader.cancel();
    await reader.cancel();
    expect(closed).toBe(1);
  });

  it('holds the slot until the running batch query returns after a cancel', async () => {
    let closed = 0;
    let release!: () => void;
    const gate = new Promise<void>((resolve) => { release = resolve; });
    let calls = 0;
    const s = stream(async () => {
      calls++;
      await gate;
      return { rows: [1, 2], next: 2 };
    }, () => closed++);
    const reader = s.getReader();
    const first = reader.read();
    await vi.waitFor(() => expect(calls).toBe(1));
    await reader.cancel();
    expect(closed).toBe(0);
    release();
    await first.catch(() => undefined);
    await vi.waitFor(() => expect(closed).toBe(1));
    expect(calls).toBe(1);
  });
});
