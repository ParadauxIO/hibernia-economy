import { beforeEach, describe, expect, it, vi } from 'vitest';

const players = vi.hoisted(() => ({ findPlayerByUuid: vi.fn() }));
vi.mock('@/lib/sql/players', () => players);

import { resetCacheForTests, cacheStatsForTests } from '@/lib/cache';
import { playerKnown, resetPlayerKnownForTests } from '@/lib/services/avatar';

const UUID = '069a79f444e94726a5befca90e38aaf5';

beforeEach(() => {
  vi.resetAllMocks();
  resetCacheForTests();
  resetPlayerKnownForTests();
});

describe('playerKnown', () => {
  it('caches a known player, so the directory is asked once', async () => {
    players.findPlayerByUuid.mockResolvedValue({ name: 'Notch' });
    expect(await playerKnown(UUID)).toBe(true);
    expect(await playerKnown(UUID)).toBe(true);
    expect(players.findPlayerByUuid).toHaveBeenCalledTimes(1);
  });

  it('keeps an unknown UUID out of the shared cache and answers it from a bounded process list', async () => {
    players.findPlayerByUuid.mockResolvedValue(null);
    expect(await playerKnown(UUID)).toBe(false);
    expect(await playerKnown(UUID)).toBe(false);
    expect(players.findPlayerByUuid).toHaveBeenCalledTimes(1);
    expect(cacheStatsForTests().keys.filter((k) => k.includes('avatar-player'))).toEqual([]);
  });

  it('lets the player appear once the unknown answer has expired', async () => {
    vi.useFakeTimers();
    try {
      players.findPlayerByUuid.mockResolvedValue(null);
      expect(await playerKnown(UUID)).toBe(false);
      players.findPlayerByUuid.mockResolvedValue({ name: 'Notch' });
      vi.advanceTimersByTime(11 * 60_000);
      expect(await playerKnown(UUID)).toBe(true);
    } finally { vi.useRealTimers(); }
  });

  it('does not treat a database error as an unknown player', async () => {
    players.findPlayerByUuid.mockRejectedValueOnce(new Error('database down'));
    await expect(playerKnown(UUID)).rejects.toThrow('database down');
    players.findPlayerByUuid.mockResolvedValue({ name: 'Notch' });
    expect(await playerKnown(UUID)).toBe(true);
  });
});
