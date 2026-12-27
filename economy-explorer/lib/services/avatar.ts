import { memo } from '@/lib/cache';
import { findPlayerByUuid } from '@/lib/sql/players';

const TEN_MINUTES = 10 * 60_000;

/**
 * Whether the player directory has this UUID. The avatar route fetches a head
 * only for known players; answers, positive and negative, are cached per UUID.
 */
export function playerKnown(uuid: string): Promise<boolean> {
  return memo(`avatar-player:v1:${uuid}`, TEN_MINUTES, async () => (await findPlayerByUuid(uuid)) !== null);
}
