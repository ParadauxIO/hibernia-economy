import { permissionsFor } from '../role-fixtures';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Viewer } from '@/lib/auth/viewer';
import { getMarketFirmPage } from '@/lib/services/market';
import { getMarketFirm, getMarketFirmIdentity, listFirmMarketItems } from '@/lib/sql/market';
import { hasFirmAction } from '@/lib/sql/firmAccess';
import { auditView } from '@/lib/audit';

// The firm market page decides access before it runs any query whose cost
// depends on the firm's sales (ADT-276).
vi.mock('@/lib/sql/market', () => ({ getMarketFirm: vi.fn(), getMarketFirmIdentity: vi.fn(), listFirmMarketItems: vi.fn() }));
vi.mock('@/lib/sql/firmAccess', () => ({ hasFirmAction: vi.fn() }));
vi.mock('@/lib/audit', () => ({ auditView: vi.fn() }));
vi.mock('@/lib/cache', () => ({ memo: (_key: string, _ms: number, produce: () => Promise<unknown>) => produce() }));
vi.mock('@/lib/auth/linked', () => ({ requireLinkedViewer: vi.fn() }));

const base = { anon: false as const, keycloakSub: 'sub', minecraftUuid: 'uuid', minecraftName: null, linked: true };
const player: Viewer = { ...base, role: 'player', capabilities: ['player'], permissions: permissionsFor('player') };
const moderator: Viewer = { ...base, role: 'moderator', capabilities: ['player', 'moderator'], permissions: permissionsFor('player', 'moderator') };
const anon: Viewer = { anon: true, minecraftUuid: null, permissions: new Set() } as unknown as Viewer;
const identity = { firm_id: 7, display_name: 'Acme', sale_count: 0, total_quantity: 0, total_volume: '0.00' };
const totals = { ...identity, sale_count: 3, total_quantity: 9, total_volume: '12.00' };

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getMarketFirmIdentity).mockResolvedValue(identity);
  vi.mocked(getMarketFirm).mockResolvedValue(totals);
  vi.mocked(listFirmMarketItems).mockResolvedValue([]);
  vi.mocked(hasFirmAction).mockResolvedValue(false);
});

describe('getMarketFirmPage', () => {
  it.each([['a player without firm access', player], ['an anonymous visitor', anon]])('runs no totals or item query for %s', async (_n, viewer) => {
    const page = await getMarketFirmPage(viewer, 7, 30);
    expect(page).toEqual({ firm: identity, figures: null });
    expect(getMarketFirm).not.toHaveBeenCalled();
    expect(listFirmMarketItems).not.toHaveBeenCalled();
    expect(auditView).not.toHaveBeenCalled();
  });

  it('still answers not found for a firm with no sales, for a refused viewer', async () => {
    vi.mocked(getMarketFirmIdentity).mockResolvedValue(null);
    expect(await getMarketFirmPage(player, 7, 30)).toBeNull();
  });

  it('returns the figures and audits a staff viewer who has no firm role', async () => {
    const page = await getMarketFirmPage(moderator, 7, 30);
    expect(page?.figures?.firm).toEqual(totals);
    expect(getMarketFirm).toHaveBeenCalledWith(7, 30);
    expect(auditView).toHaveBeenCalledTimes(1);
  });

  it('renders a firm with sales but none in the window with zero totals', async () => {
    vi.mocked(getMarketFirm).mockResolvedValue(identity);
    const page = await getMarketFirmPage(moderator, 7, 30);
    expect(page?.figures).toEqual({ firm: identity, items: [] });
  });
});
