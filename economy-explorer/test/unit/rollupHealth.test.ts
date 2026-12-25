import { beforeEach, expect, it, vi } from 'vitest';
const mocks = vi.hoisted(() => ({ runs: vi.fn(), coverage: vi.fn() }));
vi.mock('@/lib/db', () => ({ binToUuid: (v: unknown) => v }));
vi.mock('@/lib/sql/rollup', () => ({ selectRunSummary: mocks.runs, selectCoverage: mocks.coverage }));
import { rollupHealth } from '@/lib/services/rollup';

const NOW = new Date('2026-10-27T12:00:00Z');
const job = (name: string, to: string) => ({ job: name, from_day: '2026-01-01', to_day: to, history_complete: 1, updated_at: NOW.toISOString() });

beforeEach(() => {
  mocks.runs.mockResolvedValue({ last_success_at: new Date(NOW.getTime() - 60_000).toISOString(), last_error_at: null, errors_last_hour: 0 });
});

it('is not stale when every job covers at least yesterday', async () => {
  mocks.coverage.mockResolvedValue([job('account_day', '2026-10-27'), job('item_day', '2026-10-26')]);
  expect(await rollupHealth(NOW)).toMatchObject({ stale: false, behindJobs: [] });
});

it('is stale when one job lags even though other jobs succeeded a minute ago', async () => {
  mocks.coverage.mockResolvedValue([job('account_day', '2026-10-27'), job('item_day', '2026-10-24')]);
  expect(await rollupHealth(NOW)).toMatchObject({ stale: true, behindJobs: ['item_day'] });
});
