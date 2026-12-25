import 'server-only';
import type { Kysely } from 'kysely';
import { withQueryLabel } from '@/lib/metrics';
import { addDays, daysBetween, eachDay, utcDay } from './days';
import type { LeaderLease } from './lease';
import { LEASE_RENEW_MS } from './lease';
import { rollupMetrics } from './metrics';
import { DEFAULT_ROLLUP_CONFIG, type RollupConfig } from './config';
import {
  ROLLUP_JOBS, type DayJob, earliestDay, failedJobDays, jobsRecomputedSince, lastNightly, logRun, markHistoryComplete, pairDayPruneRange,
  prunePairDays, pruneRuns, readCoverage, recomputeDay, snapshotWealth,
} from './steps';

// The in-process scheduler (spec §4.2). Every tick (ROLLUP_TICK_MS, default 5
// minutes) the leader:
//   1. recomputes today (UTC), plus any days a job missed (each job from its own
//      coverage, oldest first so coverage stays contiguous, at most
//      FRESH_CATCHUP_DAYS per job per tick and not past one tick's length). Yesterday is recomputed every tick
//      only for the first hour after 00:00 UTC (ROLLUP_YESTERDAY_WINDOW_MS),
//      while late settlements and the tail of the day land, then once more to
//      finalise it; after that the nightly pass owns it;
//   2. refreshes today's wealth snapshot at most every ROLLUP_WEALTH_EVERY_MS
//      (default 15 minutes);
//   3. once a night (first tick after 00:15 UTC), recomputes today-8..today-2,
//      absorbing late settlement_time updates, and prunes staging and run-log
//      rows. A step that failed is retried on later ticks on its own, not by
//      repeating the pass. A late change to day D after its first-hour window is therefore
//      picked up by the nightly pass on D+2 (D is then today-2);
//   4. spends the rest of the tick backfilling history newest-first, one day
//      per transaction, pausing ROLLUP_BACKFILL_PAUSE_MS between days.
// Every step is idempotent (delete + insert of whole days), so a crash, a
// restart or a brief overlap between two leaders only repeats work.

// eslint-disable-next-line @typescript-eslint/no-explicit-any
type Executor = Kysely<any>;

/** Which part of a round a step belongs to, for metrics. */
type Pass = 'fresh' | 'nightly' | 'backfill';

const NIGHTLY_AFTER_MINUTES = 15;
const NIGHTLY_DAYS = 7;
/** Missed days one job catches up per tick, beyond today. */
const FRESH_CATCHUP_DAYS = 7;
/** Failed nightly job-days retried per tick. */
const RETRY_PER_TICK = 8;
const RUN_LOG_KEEP_DAYS = 7;
/**
 * Backfill stops this long before the next tick is due (a fifth of the tick, at
 * most a minute: 60 s of a 5-minute tick), and never starts a day it does not
 * expect to finish by then, so a backfill day cannot run into the next tick and
 * make it skip today's recompute.
 */
export function backfillMarginMs(tickMs: number): number {
  return Math.min(60_000, tickMs / 5);
}
const DAY_MS = 86_400_000;

export interface WorkerDeps {
  db: Executor;
  lease: LeaderLease;
  now?: () => Date;
  /** Cadences; defaults in lib/rollup/config.ts. */
  config?: Partial<RollupConfig>;
  log?: Pick<Console, 'info' | 'warn'>;
}

export interface TickResult {
  leader: boolean;
  freshDays: string[];
  wealth: boolean;
  nightly: boolean;
  backfilled: string[];
  errors: number;
}

export class RollupWorker {
  private readonly db: Executor;
  private readonly lease: LeaderLease;
  private readonly now: () => Date;
  private readonly config: RollupConfig;
  private lastWealthAt: number | null = null;
  /** Duration of the last backfilled day, to avoid starting one that overruns the tick. */
  private lastBackfillMs = 0;
  private readonly log: Pick<Console, 'info' | 'warn'>;
  private tickTimer: NodeJS.Timeout | null = null;
  private renewTimer: NodeJS.Timeout | null = null;
  private running: Promise<TickResult> | null = null;
  private stopping = false;

  constructor(deps: WorkerDeps) {
    this.db = deps.db;
    this.lease = deps.lease;
    this.now = deps.now ?? (() => new Date());
    this.config = { ...DEFAULT_ROLLUP_CONFIG, ...deps.config };
    this.log = deps.log ?? console;
  }

  start(): void {
    this.stopping = false;
    const tick = () => { void this.tick().catch((e: unknown) => this.log.warn('[rollup] tick failed', e)); };
    this.tickTimer = setInterval(tick, this.config.tickMs);
    this.renewTimer = setInterval(() => { if (this.lease.held) void this.lease.renew(); }, LEASE_RENEW_MS);
    this.tickTimer.unref();
    this.renewTimer.unref();
    tick();
  }

  /** Stop scheduling, let the current step finish, and release the lease. */
  async stop(): Promise<void> {
    this.stopping = true;
    if (this.tickTimer) clearInterval(this.tickTimer);
    if (this.renewTimer) clearInterval(this.renewTimer);
    this.tickTimer = this.renewTimer = null;
    await this.running?.catch(() => undefined);
    await this.lease.release();
    rollupMetrics().leader.set(0);
  }

  /** False once stop() has been called; re-read after every await. */
  private active(): boolean {
    return !this.stopping;
  }

  /** One scheduling round. Overlapping calls share the round in progress. */
  tick(deadline?: number): Promise<TickResult> {
    if (!this.running) {
      this.running = this.round(deadline ?? this.now().getTime() + this.config.tickMs - backfillMarginMs(this.config.tickMs))
        .finally(() => { this.running = null; });
    }
    return this.running;
  }

  private async round(deadline: number): Promise<TickResult> {
    const result: TickResult = { leader: false, freshDays: [], wealth: false, nightly: false, backfilled: [], errors: 0 };
    const leading = this.active() && await this.lease.acquire();
    rollupMetrics().leader.set(leading ? 1 : 0);
    if (!leading) return result;
    result.leader = true;
    const today = utcDay(this.now());

    const plan = await this.freshPlan(today);
    const freshDeadline = this.now().getTime() + this.config.tickMs;
    const failing = new Set<DayJob>();
    for (const [day, jobs] of plan) {
      // Today always runs; a catch-up day does not start past one tick's length.
      if (day !== today && result.freshDays.length > 0 && this.now().getTime() >= freshDeadline) continue;
      // A job whose earlier day failed cannot extend its coverage past that day:
      // leave its later days for the tick that fixes it.
      const runnable = jobs.filter((job) => !failing.has(job));
      if (runnable.length === 0) continue;
      result.freshDays.push(day);
      for (const job of await this.runJobs(day, runnable, 'fresh')) { failing.add(job); result.errors++; }
    }
    await this.reportLag(today);
    const now = this.now().getTime();
    if (this.lastWealthAt === null || now - this.lastWealthAt >= this.config.wealthEveryMs) {
      const failed = await this.step('wealth', today, 'fresh', () => snapshotWealth(this.db, today));
      if (!failed) this.lastWealthAt = now;
      result.errors += failed;
      result.wealth = true;
    }

    if (await this.nightlyDue(today)) {
      result.nightly = true;
      result.errors += await this.nightly(today);
    } else {
      result.errors += await this.retryFailed(today);
    }

    // Start another day only if the last one would still fit before the deadline.
    while (this.active() && this.lease.held && this.now().getTime() + this.lastBackfillMs < deadline) {
      const started = this.now().getTime();
      const day = await this.backfillOne(today);
      if (!day) break;
      this.lastBackfillMs = this.now().getTime() - started;
      result.backfilled.push(day.day);
      result.errors += day.errors;
      // A failed day is retried next tick, not hammered in this one.
      if (day.errors > 0) break;
      await new Promise((resolve) => setTimeout(resolve, this.config.backfillPauseMs));
    }
    return result;
  }

  /**
   * What the fresh pass runs, by day, oldest first: today; each job's own missed
   * days (from its coverage, capped), so one lagging job does not make the others
   * redo days they already cover; and yesterday while it is still settling:
   * inside the window after 00:00 UTC for every job, or afterwards for the jobs
   * that have not recomputed it once since the window closed.
   */
  async freshPlan(today: string): Promise<Map<string, DayJob[]>> {
    const yesterday = addDays(today, -1);
    const coverage = await readCoverage(this.db);
    const unsettled = await this.unsettledJobs(today);
    const byDay = new Map<string, DayJob[]>();
    const add = (day: string, job: DayJob) => byDay.set(day, [...(byDay.get(day) ?? []), job]);
    for (const job of ROLLUP_JOBS) {
      const to = coverage.get(job)?.to_day;
      // First run: start coverage at yesterday.
      const from = to ? addDays(to, 1) : yesterday;
      if (from < today) for (const day of eachDay({ from, to: yesterday }).slice(0, FRESH_CATCHUP_DAYS)) add(day, job);
      else if (unsettled.has(job)) add(yesterday, job);
      add(today, job);
    }
    return new Map([...byDay].sort(([x], [y]) => (x < y ? -1 : 1)));
  }

  /** The days the fresh pass would run now. */
  async freshDays(today: string): Promise<string[]> {
    return [...(await this.freshPlan(today)).keys()];
  }

  private async unsettledJobs(today: string): Promise<Set<DayJob>> {
    const windowEnd = Date.parse(`${today}T00:00:00Z`) + this.config.yesterdayWindowMs;
    if (this.now().getTime() < windowEnd) return new Set(ROLLUP_JOBS);
    const done = await jobsRecomputedSince(this.db, addDays(today, -1), new Date(Math.min(windowEnd, Date.parse(`${today}T00:00:00Z`) + DAY_MS)));
    return new Set(ROLLUP_JOBS.filter((job) => !done.has(job)));
  }

  /** Per-job lag behind today, for the per-job alert. */
  private async reportLag(today: string): Promise<void> {
    const coverage = await readCoverage(this.db);
    for (const job of ROLLUP_JOBS) {
      const to = coverage.get(job)?.to_day;
      rollupMetrics().daysBehind.set({ job }, to ? Math.max(0, daysBetween(to, today)) : 0);
    }
  }

  private async nightlyDue(today: string): Promise<boolean> {
    const now = this.now();
    if (now.getUTCHours() * 60 + now.getUTCMinutes() < NIGHTLY_AFTER_MINUTES) return false;
    const last = await lastNightly(this.db);
    return last === null || last < today;
  }

  private async nightly(today: string): Promise<number> {
    const startedAt = this.now();
    let errors = 0;
    for (const day of eachDay({ from: addDays(today, -1 - NIGHTLY_DAYS), to: addDays(today, -2) })) {
      if (!this.active() || !this.lease.held) return errors + 1;
      errors += await this.runDay(day, ROLLUP_JOBS, 'nightly');
    }
    const coverage = await readCoverage(this.db);
    const prune = pairDayPruneRange(today, coverage.get('pair_month')?.from_day ?? null);
    let rows = 0;
    try {
      await withQueryLabel('rollup:prune', async () => {
        if (prune) rows += await prunePairDays(this.db, prune);
        rows += await pruneRuns(this.db, RUN_LOG_KEEP_DAYS);
      });
    } catch (e) {
      errors++;
      const message = e instanceof Error ? e.message : String(e);
      this.log.warn(`[rollup] nightly prune failed: ${message}`);
      await this.record({ job: 'nightly_prune', day: today, startedAt, rows: 0, error: message });
    }
    // The pass is complete once every step has been attempted. A failed step is
    // in the run log under its own job and is retried by retryFailed, so the
    // pass itself is not repeated.
    await this.record({ job: 'nightly', day: today, startedAt, rows, error: null });
    return errors;
  }

  /** Retry job-days from the nightly window that failed and have not succeeded since. */
  private async retryFailed(today: string): Promise<number> {
    let failed: { job: DayJob; day: string }[];
    try {
      failed = await failedJobDays(this.db, addDays(today, -1 - NIGHTLY_DAYS), addDays(today, -2));
    } catch (e) {
      this.log.warn('[rollup] could not read failed steps', e);
      return 0;
    }
    let errors = 0;
    for (const { job, day } of failed.slice(0, RETRY_PER_TICK)) {
      if (!this.active() || !this.lease.held) break;
      errors += await this.step(job, day, 'nightly', () => recomputeDay(this.db, job, day));
    }
    return errors;
  }

  /** Recompute the next older day for every job whose history is incomplete. */
  async backfillOne(today: string): Promise<{ day: string; errors: number } | null> {
    const coverage = await readCoverage(this.db);
    const due = new Map<string, DayJob[]>();
    for (const job of ROLLUP_JOBS) {
      const row = coverage.get(job);
      if (!row || row.history_complete) continue;
      const earliest = await earliestDay(this.db, job);
      const next = addDays(row.from_day, -1);
      if (earliest === null || next < earliest || next >= today) {
        await markHistoryComplete(this.db, job);
        rollupMetrics().backfillRemaining.set({ job }, 0);
        continue;
      }
      rollupMetrics().backfillRemaining.set({ job }, daysBetween(earliest, row.from_day));
      due.set(next, [...(due.get(next) ?? []), job]);
    }
    if (due.size === 0) return null;
    const day = [...due.keys()].sort().at(-1)!;
    return { day, errors: await this.runDay(day, due.get(day)!, 'backfill') };
  }

  /** Run the given jobs for one day; returns the jobs that failed. */
  private async runJobs(day: string, jobs: readonly DayJob[], pass: Pass): Promise<DayJob[]> {
    const failed: DayJob[] = [];
    for (const job of jobs) {
      if (!this.active()) break;
      if (await this.step(job, day, pass, () => recomputeDay(this.db, job, day))) failed.push(job);
    }
    return failed;
  }

  /** Run the given jobs for one day; returns the number that failed. */
  private async runDay(day: string, jobs: readonly DayJob[], pass: Pass): Promise<number> {
    return (await this.runJobs(day, jobs, pass)).length;
  }

  /** One job-day: its queries are labelled rollup:<job> in explorer_db_query_seconds. */
  private async step(job: string, day: string, pass: Pass, work: () => Promise<number>): Promise<number> {
    const startedAt = this.now();
    const m = rollupMetrics();
    const end = m.stepSeconds.startTimer({ job, pass });
    try {
      const rows = await withQueryLabel(`rollup:${job}`, work);
      end();
      m.steps.inc({ job, pass, outcome: 'ok' });
      m.lastSuccess.set({ job }, Date.now() / 1000);
      await this.record({ job, day, startedAt, rows, error: null });
      return 0;
    } catch (e) {
      end();
      m.steps.inc({ job, pass, outcome: 'error' });
      const message = e instanceof Error ? e.message : String(e);
      // The run log keeps the error; the warning is what the log pipeline sees.
      this.log.warn(`[rollup] ${job} ${day} failed (${pass}): ${message}`);
      await this.record({ job, day, startedAt, rows: 0, error: message });
      return 1;
    }
  }

  private async record(entry: { job: string; day: string; startedAt: Date; rows: number; error: string | null }) {
    try {
      await withQueryLabel('rollup:run_log', () => logRun(this.db, { ...entry, finishedAt: this.now() }));
    } catch (e) {
      this.log.warn('[rollup] could not write the run log', e);
    }
  }
}
