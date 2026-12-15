import { beforeEach, expect, it, vi } from 'vitest';
import { playerPayment } from '@/lib/actions/playerPayments';

const api = vi.hoisted(() => ({
  decideDebit: vi.fn(),
  payFineNotice: vi.fn(),
  requireFeatureEnabled: vi.fn(),
  requireLinkedViewer: vi.fn(),
  revalidatePath: vi.fn(),
}));
vi.mock('next/cache', () => api);
vi.mock('@/lib/auth/linked', () => api);
vi.mock('@/lib/treasury', () => api);
vi.mock('@/lib/featureFlags', () => api);

beforeEach(() => {
  vi.clearAllMocks();
  api.requireLinkedViewer.mockResolvedValue({ anon: false, permissions: ['player.read'] });
});

function submit(action: string, id = '12') {
  const form = new FormData();
  form.set('action', action);
  form.set('player', 'ignored');
  return playerPayment(id, '', form);
}

it('only sends the agreement ID and the linked player’s choice', async () => {
  expect(await submit('approve')).toBe('');
  expect(await submit('decline')).toBe('');
  expect(api.decideDebit.mock.calls).toEqual([['12', true], ['12', false]]);
  expect(api.requireFeatureEnabled).toHaveBeenCalledWith('business.direct_debits');
  expect(api.revalidatePath).toHaveBeenCalledWith('/me', 'layout');
});

it('refuses malformed, paused and unauthorized requests before making a payment', async () => {
  expect(await submit('pay', '../12')).toBeTruthy();
  expect(await submit('charge')).toBeTruthy();
  api.requireFeatureEnabled.mockRejectedValueOnce(new Error('paused'));
  expect(await submit('approve')).toBeTruthy();
  api.requireLinkedViewer.mockResolvedValueOnce({ anon: false, permissions: [] });
  await expect(submit('pay')).rejects.toThrow();
  expect(api.payFineNotice).not.toHaveBeenCalled();
  expect(api.decideDebit).not.toHaveBeenCalled();
});

it('settles a fine through the department feature only', async () => {
  expect(await submit('pay')).toBe('');
  expect(api.requireFeatureEnabled).toHaveBeenCalledWith('treasury.government_api_keys');
  expect(api.payFineNotice).toHaveBeenCalledWith('12');
  expect(api.decideDebit).not.toHaveBeenCalled();
});
