import { beforeEach, expect, it, vi } from 'vitest';
import { playerPayment } from '@/lib/actions/playerPayments';

const api = vi.hoisted(() => ({
  decideDebit: vi.fn(),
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
  for (const id of ['../12', '12/../13', '12#', '12?x=1', '012', '0', '-1', '1.5', '', ' 12']) {
    expect(await submit('approve', id)).toBe('Invalid request.');
  }
  expect(await submit('charge')).toBe('Choose an action.');
  api.requireFeatureEnabled.mockRejectedValueOnce(new Error('paused'));
  expect(await submit('approve')).toBe('Could not confirm the change. Refresh to check the latest status before retrying.');
  api.requireLinkedViewer.mockResolvedValueOnce({ anon: false, permissions: [] });
  await expect(submit('pay')).rejects.toThrow();
  expect(api.decideDebit).not.toHaveBeenCalled();
});
