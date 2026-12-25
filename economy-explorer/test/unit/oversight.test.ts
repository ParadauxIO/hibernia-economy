import { beforeEach, expect, it, vi } from 'vitest';
import { saveOversight } from '@/lib/actions/oversight';
import type { Permission } from '@/lib/auth/policy';

const mocks = vi.hoisted(() => ({
  permissions: [] as Permission[],
  requireFeatureEnabled: vi.fn(),
  setKeyLimits: vi.fn(),
  interveneDebit: vi.fn(),
  auditMutation: vi.fn(),
}));
vi.mock('next/cache', () => ({ revalidatePath: vi.fn() }));
vi.mock('@/lib/auth/linked', () => ({
  requireLinkedViewer: async () => ({ anon: false, permissions: mocks.permissions }),
}));
vi.mock('@/lib/treasury', () => mocks);
vi.mock('@/lib/featureFlags', () => mocks);
vi.mock('@/lib/audit', () => mocks);

const NOT_CONFIRMED = 'Could not confirm the change. Refresh to check the latest state and your permissions before retrying.';
const INVALID_INPUT = 'Check the reason and any limits. Use positive amounts or zero with up to two decimals.';

beforeEach(() => {
  vi.clearAllMocks();
  mocks.permissions = ['direct_debits.read', 'api_keys.read'];
});

const limits = { type: 'limits', revision: 1, id: '17', daily: '30', payment: '0', reason: 'Review' };
const hold = { type: 'mandate', id: '12', expected: 'ACTIVE', next: 'HELD', reason: 'Dispute' };

it('denies read-only changes before reaching REST', async () => {
  for (const change of [limits, hold]) expect(await saveOversight(change)).toEqual({ error: NOT_CONFIRMED });
  expect(mocks.requireFeatureEnabled).not.toHaveBeenCalled();
  expect(mocks.setKeyLimits).not.toHaveBeenCalled();
  expect(mocks.interveneDebit).not.toHaveBeenCalled();
});

it('checks the release flag and validates amounts even for operators', async () => {
  mocks.permissions.push('api_keys.limits', 'direct_debits.manage');
  for (const change of [limits, hold]) {
    mocks.requireFeatureEnabled.mockRejectedValueOnce(new Error('paused'));
    expect(await saveOversight(change)).toEqual({ error: NOT_CONFIRMED });
  }
  expect(mocks.requireFeatureEnabled.mock.calls).toEqual([['treasury.government_api_keys'], ['business.direct_debits']]);
  for (const daily of ['-1', '0.001', '1e3']) {
    expect(await saveOversight({ ...limits, daily })).toEqual({ error: INVALID_INPUT });
  }
  expect(mocks.setKeyLimits).not.toHaveBeenCalled();
  expect(mocks.interveneDebit).not.toHaveBeenCalled();
  expect(mocks.auditMutation).not.toHaveBeenCalled();
});

it('keeps blank and zero distinct and audits the linked action', async () => {
  mocks.permissions.push('api_keys.limits');
  expect(await saveOversight({ ...limits, daily: '' })).toEqual({ error: null });
  expect(mocks.setKeyLimits).toHaveBeenCalledWith('17', 1, '0', '', 'Review');
  expect(mocks.auditMutation).toHaveBeenCalledWith(expect.anything(), expect.objectContaining({
    action: 'api_key.limits', targetId: '17',
  }));
});
