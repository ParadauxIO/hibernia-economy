import { beforeEach, expect, it, vi } from 'vitest';
const mocks = vi.hoisted(() => ({ getMarketFirms: vi.fn() }));
vi.mock('@/lib/services/market', () => ({ getMarketFirms: mocks.getMarketFirms }));
vi.mock('@/lib/auth/viewer', () => ({ getViewer: async () => ({ anon: true }) }));
vi.mock('@/lib/auth/access', () => ({ hasPermission: () => false }));
import MarketFirmsPage from '@/app/chestshop/firms/page';

beforeEach(() => {
  mocks.getMarketFirms.mockReset();
  mocks.getMarketFirms.mockResolvedValue({ firms: [], total: 120 });
});

it('asks the ranking for the last real page when the page number is past the end', async () => {
  await MarketFirmsPage({ searchParams: Promise.resolve({ page: '9000' }) });
  const offsets = mocks.getMarketFirms.mock.calls.map(c => c[1]);
  expect(Math.max(...offsets)).toBe(100);
});

it('runs a single ranking query for the first page', async () => {
  await MarketFirmsPage({ searchParams: Promise.resolve({}) });
  expect(mocks.getMarketFirms).toHaveBeenCalledTimes(1);
  expect(mocks.getMarketFirms).toHaveBeenCalledWith(50, 0);
});
