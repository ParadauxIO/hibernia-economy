import { NextRequest } from 'next/server';
import { beforeEach, describe, expect, it, vi } from 'vitest';

const suggest = vi.hoisted(() => vi.fn());
vi.mock('@/lib/services/search', () => ({ suggest }));
const getViewer = vi.hoisted(() => vi.fn());
vi.mock('@/lib/auth/viewer', () => ({ getViewer }));
const linked = { anon: false, linked: true, minecraftUuid: '00000000-0000-0000-0000-00000000a1ce' };
const { GET } = await import('@/app/api/search/preview/route');

describe('GET /api/search/preview', () => {
  beforeEach(() => { suggest.mockReset(); getViewer.mockResolvedValue(linked); });

  it.each([[{ anon: true }, 401], [{ anon: false, linked: false, minecraftUuid: null }, 403]])('refuses %j before searching', async (viewer, status) => {
    getViewer.mockResolvedValue(viewer);
    const res = await GET(new NextRequest('http://x/api/search/preview?q=ac'));
    expect(res.status).toBe(status);
    expect(suggest).not.toHaveBeenCalled();
  });

  it('returns searchPreview-shaped results plus items, with the limit clamped', async () => {
    suggest.mockResolvedValue([
      { kind: 'account', label: 'Acme', account_id: 3 },
      { kind: 'item', label: 'Diamond', item_key: 'DIAMOND' },
      { kind: 'player', label: 'Alice' },
    ]);
    const res = await GET(new NextRequest('http://x/api/search/preview?q=ac&limit=99'));
    expect(suggest).toHaveBeenCalledWith('ac', { limit: 8, kinds: ['account', 'firm', 'player', 'item'] });
    expect(await res.json()).toEqual({
      results: [{ kind: 'account', label: 'Acme', account_id: 3 }, { kind: 'player', label: 'Alice' }],
      items: [{ kind: 'item', label: 'Diamond', item_key: 'DIAMOND' }],
    });
  });

  it('defaults the limit and passes short queries through to the service rule', async () => {
    suggest.mockResolvedValue([]);
    await GET(new NextRequest('http://x/api/search/preview?q=a'));
    expect(suggest).toHaveBeenLastCalledWith('a', { limit: 4, kinds: ['account', 'firm', 'player', 'item'] });
  });
});
