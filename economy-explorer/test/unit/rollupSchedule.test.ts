import { describe, it, expect, vi, beforeEach } from 'vitest';
import { DEFAULT_ROLLUP_CONFIG, rollupConfig } from '@/lib/rollup/config';
import type * as Steps from '@/lib/rollup/steps';

// The worker's scheduling decisions on a fake clock, with the step layer
// replaced by an in-memory fake: which days each tick recomputes, how often
// wealth is snapshotted, and what the nightly pass covers.

interface Run { job: string; day: string | null; startedAt: Date; error: string | null }
const state = vi.hoisted(() => ({
  coverage: new Map<string, { job: string; from_day: string; to_day: string; history_complete: number }>(),
  runs: [] as { job: string; day: string | null; startedAt: Date; error: string | null }[],
  recomputed: [] as { job: string; day: string; at: Date }[],
  wealth: [] as { day: string; at: Date }[],
  clock: new Date(0),
  /** Simulated duration of each job-day recompute. */
  stepMs: 0,
  earliest: null as string | null,
  /** "job:day" pairs whose recompute throws. */
  failing: new Set<string>(),
}));

vi.mock('@/lib/rollup/steps', async (importOriginal) => {
  const actual = await importOriginal<typeof Steps>();
  const { addDays } = await import('@/lib/rollup/days');
  const cover = (job: string, day: string) => {
    const row = state.coverage.get(job);
    if (!row) state.coverage.set(job, { job, from_day: day, to_day: day, history_complete: 1 });
    else if (day === addDays(row.to_day, 1)) row.to_day = day;
    else if (day === addDays(row.from_day, -1)) row.from_day = day;
  };
  return {
    ROLLUP_JOBS: actual.ROLLUP_JOBS,
    pairDayPruneRange: actual.pairDayPruneRange,
    readCoverage: async () => new Map(state.coverage),
    recomputeDay: async (_db: unknown, job: string, day: string) => {
      state.recomputed.push({ job, day, at: state.clock });
      state.clock = new Date(state.clock.getTime() + state.stepMs);
      if (state.failing.has(`${job}:${day}`)) throw new Error('data-dependent failure');
      cover(job, day);
      return 1;
    },
    snapshotWealth: async (_db: unknown, day: string) => { state.wealth.push({ day, at: state.clock }); return 1; },
    logRun: async (_db: unknown, entry: Run) => { state.runs.push(entry); },
    jobsRecomputedSince: async (_db: unknown, day: string, since: Date) =>
      new Set(state.runs.filter((r) => r.day === day && r.error === null && r.startedAt >= since).map((r) => r.job)),
    failedJobDays: async (_db: unknown, from: string, to: string) => {
      const out = new Map<string, { job: string; day: string }>();
      for (const r of state.runs) {
        if (r.error === null || r.day === null || r.day < from || r.day > to) continue;
        const fixed = state.runs.some((o) => o.job === r.job && o.day === r.day && o.error === null && o.startedAt >= r.startedAt);
        if (!fixed && (ROLLUP_JOBS as readonly string[]).includes(r.job)) out.set(`${r.job}:${r.day}`, { job: r.job, day: r.day });
      }
      return [...out.values()].sort((a, b) => a.day.localeCompare(b.day) || a.job.localeCompare(b.job));
    },
    lastNightly: async () => state.runs.filter((r) => r.job === 'nightly' && r.error === null).map((r) => r.day!).sort().at(-1) ?? null,
    earliestDay: async () => state.earliest,
    markHistoryComplete: async (_db: unknown, job: string) => { state.coverage.get(job)!.history_complete = 1; },
    prunePairDays: async () => 0,
    pruneRuns: async () => 0,
  };
});

import { RollupWorker, backfillMarginMs } from '@/lib/rollup/worker';
import { LeaderLease } from '@/lib/rollup/lease';
import { ROLLUP_JOBS } from '@/lib/rollup/steps';

const at = (iso: string) => { state.clock = new Date(iso); };
const worker = () => new RollupWorker({
  db: {} as never, lease: new LeaderLease(null, 'k', 'h'), now: () => state.clock,
  log: { info: () => {}, warn: () => {} },
});
/** One tick with no backfill time; returns the days it recomputed. */
async function tick(w: RollupWorker, iso: string) {
  at(iso);
  return (await w.tick(0)).freshDays;
}

beforeEach(() => {
  state.coverage.clear();
  state.runs.length = 0;
  state.recomputed.length = 0;
  state.wealth.length = 0;
  state.failing.clear();
});

describe('rollup schedule', () => {
  it('recomputes yesterday only in the first hour after midnight UTC, then once to finalise it', async () => {
    const w = worker();
    expect(await tick(w, '2026-10-26T03:00:00Z')).toEqual(['2026-10-25', '2026-10-26']); // first run starts at yesterday
    expect(await tick(w, '2026-10-26T03:01:00Z')).toEqual(['2026-10-26']); // yesterday was finalised at 03:00
    expect(await tick(w, '2026-10-26T23:59:00Z')).toEqual(['2026-10-26']);
    expect(await tick(w, '2026-10-27T00:00:00Z')).toEqual(['2026-10-26', '2026-10-27']);
    expect(await tick(w, '2026-10-27T00:59:00Z')).toEqual(['2026-10-26', '2026-10-27']);
    // The window has closed; one more pass picks up the window's last minute.
    expect(await tick(w, '2026-10-27T01:00:00Z')).toEqual(['2026-10-26', '2026-10-27']);
    expect(await tick(w, '2026-10-27T01:01:00Z')).toEqual(['2026-10-27']);
    expect(await tick(w, '2026-10-27T15:00:00Z')).toEqual(['2026-10-27']);
  });

  it('a late settlement_time change to a finalised day is picked up by the nightly pass two days later', async () => {
    const w = worker();
    await tick(w, '2026-10-26T03:00:00Z');
    await tick(w, '2026-10-27T01:00:00Z'); // 26 is finalised in this tick
    state.recomputed.length = 0;
    await tick(w, '2026-10-27T12:00:00Z'); // a late change to the 26th now waits for the nightly pass
    expect(state.recomputed.some((r) => r.day === '2026-10-26')).toBe(false);
    at('2026-10-28T00:20:00Z');
    const tickAt = state.clock.getTime();
    expect((await w.tick(0)).nightly).toBe(true);
    const days = [...new Set(state.recomputed.filter((r) => r.at.getTime() >= tickAt).map((r) => r.day))].sort();
    // Nightly today-8..today-2 (20..26, so the 26th), plus yesterday and today in the first-hour window.
    expect(days).toEqual(['2026-10-20', '2026-10-21', '2026-10-22', '2026-10-23', '2026-10-24', '2026-10-25',
      '2026-10-26', '2026-10-27', '2026-10-28']);
  });

  it('catches up every day missed while no worker ran, oldest first', async () => {
    const w = worker();
    await tick(w, '2026-10-22T03:00:00Z');
    expect(await tick(w, '2026-10-26T05:00:00Z')).toEqual(['2026-10-23', '2026-10-24', '2026-10-25', '2026-10-26']);
    expect(state.coverage.get('account_day')?.to_day).toBe('2026-10-26');
    expect(await tick(w, '2026-10-26T05:01:00Z')).toEqual(['2026-10-26']);
  });

  it('finalises yesterday after an outage that spanned its window', async () => {
    const w = worker();
    await tick(w, '2026-10-26T23:50:00Z'); // last pass before the outage
    expect(await tick(w, '2026-10-27T02:30:00Z')).toEqual(['2026-10-26', '2026-10-27']);
    expect(await tick(w, '2026-10-27T02:31:00Z')).toEqual(['2026-10-27']);
  });

  it('snapshots wealth at most every 15 minutes, refreshing today', async () => {
    const w = worker();
    await tick(w, '2026-10-26T03:00:00Z');
    await tick(w, '2026-10-26T03:01:00Z');
    await tick(w, '2026-10-26T03:14:59Z');
    await tick(w, '2026-10-26T03:15:00Z');
    expect(state.wealth.map((s) => s.at.toISOString())).toEqual(['2026-10-26T03:00:00.000Z', '2026-10-26T03:15:00.000Z']);
    expect(state.wealth.every((s) => s.day === '2026-10-26')).toBe(true);
  });

  it('a simulated day of default 5-minute ticks: today 288 times, yesterday 13, wealth 96, one nightly pass', async () => {
    const w = worker();
    await tick(w, '2026-10-26T23:55:00Z');
    state.recomputed.length = 0;
    state.wealth.length = 0;
    const start = Date.parse('2026-10-27T00:00:00Z');
    for (let minute = 0; minute < 1440; minute += 5) await tick(w, new Date(start + minute * 60_000).toISOString());
    const perDay = (day: string) => state.recomputed.filter((r) => r.day === day && r.job === 'account_day').length;
    expect(perDay('2026-10-27')).toBe(288);
    // 12 window ticks (00:00..00:55) plus the 01:00 finalising pass; the nightly pass covers 19..25.
    expect(perDay('2026-10-26')).toBe(13);
    expect(perDay('2026-10-25')).toBe(1);
    expect(state.wealth).toHaveLength(96);
    expect(state.recomputed).toHaveLength((288 + 13 + 7) * ROLLUP_JOBS.length);
    // Before the load review: today and yesterday every minute, wealth every minute.
    expect((1440 + 1440 + 7) * ROLLUP_JOBS.length).toBeGreaterThan(state.recomputed.length);
  });
});

describe('failing steps', () => {
  const attempts = (since: number) => state.recomputed.filter((r) => r.at.getTime() >= since).map((r) => `${r.job}:${r.day}`);

  it('recomputes only the failed job-day on the tick after a failure, not every job', async () => {
    const w = worker();
    await tick(w, '2026-10-25T05:00:00Z');
    state.failing.add('account_day:2026-10-26');
    await tick(w, '2026-10-27T05:00:00Z'); // 26 is missed by every job; one job fails it
    expect(state.coverage.get('account_day')?.to_day).toBe('2026-10-25');
    expect(state.coverage.get('economy_day')?.to_day).toBe('2026-10-27');
    state.failing.clear();
    state.recomputed.length = 0;
    expect(await tick(w, '2026-10-27T05:05:00Z')).toEqual(['2026-10-26', '2026-10-27']);
    const missedDay = state.recomputed.filter((r) => r.day === '2026-10-26');
    expect(missedDay.map((r) => r.job)).toEqual(['account_day']);
    expect(state.coverage.get('account_day')?.to_day).toBe('2026-10-27');
    state.recomputed.length = 0;
    expect(await tick(w, '2026-10-27T05:10:00Z')).toEqual(['2026-10-27']);
  });

  it('catches up at most seven missed days per job per tick, oldest first, and stops a failing job at its failed day', async () => {
    const w = worker();
    await tick(w, '2026-10-01T05:00:00Z');
    state.failing.add('account_day:2026-10-04');
    // Tonight's nightly pass already ran.
    state.runs.push({ job: 'nightly', day: '2026-10-20', startedAt: new Date('2026-10-20T00:15:00Z'), error: null });
    const days = await tick(w, '2026-10-20T05:00:00Z');
    expect(days).toEqual(['2026-10-02', '2026-10-03', '2026-10-04', '2026-10-05', '2026-10-06', '2026-10-07', '2026-10-08', '2026-10-20']);
    const accountDays = state.recomputed.filter((r) => r.job === 'account_day' && r.at.getTime() >= Date.parse('2026-10-20T05:00:00Z')).map((r) => r.day);
    expect(accountDays).toEqual(['2026-10-02', '2026-10-03', '2026-10-04']);
    expect(state.coverage.get('account_day')?.to_day).toBe('2026-10-03');
    expect(state.coverage.get('economy_day')?.to_day).toBe('2026-10-08');
  });

  it('recomputes today even when catching up outlasts the tick', async () => {
    const w = worker();
    await tick(w, '2026-10-01T05:00:00Z');
    // Tonight's nightly pass already ran.
    state.runs.push({ job: 'nightly', day: '2026-10-20', startedAt: new Date('2026-10-20T00:15:00Z'), error: null });
    state.stepMs = DEFAULT_ROLLUP_CONFIG.tickMs; // one job-day takes a whole tick
    try {
      // The oldest missed day runs; the other missed days wait for later ticks; today still runs.
      expect(await tick(w, '2026-10-20T05:00:00Z')).toEqual(['2026-10-02', '2026-10-20']);
    } finally {
      state.stepMs = 0;
    }
    expect(state.coverage.get('economy_day')?.to_day).toBe('2026-10-02');
  });

  it('a nightly pass with one failed step is not repeated in full; only that step is retried', async () => {
    const w = worker();
    await tick(w, '2026-10-27T23:00:00Z');
    state.failing.add('item_day:2026-10-22');
    at('2026-10-28T02:00:00Z');
    expect((await w.tick(0)).nightly).toBe(true);
    state.failing.clear();
    state.recomputed.length = 0;
    at('2026-10-28T02:05:00Z');
    const next = await w.tick(0);
    expect(next.nightly).toBe(false);
    expect(attempts(0).filter((a) => a.endsWith(':2026-10-22'))).toEqual(['item_day:2026-10-22']);
    state.recomputed.length = 0;
    at('2026-10-28T02:10:00Z');
    await w.tick(0);
    expect(attempts(0).filter((a) => a.endsWith(':2026-10-22'))).toEqual([]);
  });

  it('reports the failure as a warning naming the job and day', async () => {
    const warn = vi.fn();
    const w = new RollupWorker({ db: {} as never, lease: new LeaderLease(null, 'k', 'h'), now: () => state.clock, log: { info: () => {}, warn } });
    state.failing.add('type_day:2026-10-26');
    at('2026-10-26T03:00:00Z');
    expect((await w.tick(0)).errors).toBeGreaterThan(0);
    expect(warn).toHaveBeenCalledWith(expect.stringContaining('type_day 2026-10-26 failed'));
  });
});

describe('backfill deadline', () => {
  it('leaves a fifth of the tick, at most a minute', () => {
    expect(backfillMarginMs(300_000)).toBe(60_000);
    expect(backfillMarginMs(60_000)).toBe(12_000);
    expect(backfillMarginMs(3_600_000)).toBe(60_000);
  });

  it('never starts a backfill day it does not expect to finish before the next tick', async () => {
    state.earliest = '2026-01-01';
    state.stepMs = 5_000; // 40 s per day across the eight jobs
    try {
      for (const job of ROLLUP_JOBS) {
        state.coverage.set(job, { job, from_day: '2026-10-25', to_day: '2026-10-26', history_complete: 0 });
        // Yesterday was finalised after its window, so the tick is today only.
        state.runs.push({ job, day: '2026-10-25', startedAt: new Date('2026-10-26T01:00:00Z'), error: null });
      }
      // Tonight's nightly pass already ran.
      state.runs.push({ job: 'nightly', day: '2026-10-26', startedAt: new Date('2026-10-26T00:15:00Z'), error: null });
      const w = new RollupWorker({
        db: {} as never, lease: new LeaderLease(null, 'k', 'h'), now: () => state.clock,
        config: { backfillPauseMs: 0 }, log: { info: () => {}, warn: () => {} },
      });
      at('2026-10-26T12:00:00Z');
      const result = await w.tick(); // default deadline: 12:04:00 (5-minute tick, 60 s margin)
      // Today takes 40 s; four backfill days fit, ending at 12:03:20.
      expect(result.freshDays).toEqual(['2026-10-26']);
      expect(result.backfilled).toEqual(['2026-10-24', '2026-10-23', '2026-10-22', '2026-10-21']);
      expect(state.clock.toISOString()).toBe('2026-10-26T12:03:20.000Z');
      expect(state.clock.getTime()).toBeLessThanOrEqual(Date.parse('2026-10-26T12:04:00Z'));
    } finally {
      state.earliest = null;
      state.stepMs = 0;
    }
  });
});

describe('rollupConfig', () => {
  it('reads the tunables with defaults and rejects nonsense', () => {
    expect(rollupConfig({})).toEqual(DEFAULT_ROLLUP_CONFIG);
    expect(DEFAULT_ROLLUP_CONFIG).toEqual({ tickMs: 300_000, wealthEveryMs: 900_000, yesterdayWindowMs: 3_600_000, backfillPauseMs: 250 });
    expect(rollupConfig({ ROLLUP_TICK_MS: '120000', ROLLUP_WEALTH_EVERY_MS: '0', ROLLUP_YESTERDAY_WINDOW_MS: '1800000', ROLLUP_BACKFILL_PAUSE_MS: '1000' }))
      .toEqual({ tickMs: 120_000, wealthEveryMs: 0, yesterdayWindowMs: 1_800_000, backfillPauseMs: 1000 });
    expect(rollupConfig({ ROLLUP_TICK_MS: '100', ROLLUP_WEALTH_EVERY_MS: 'soon', ROLLUP_BACKFILL_PAUSE_MS: '-1' }))
      .toEqual(DEFAULT_ROLLUP_CONFIG);
  });
});
