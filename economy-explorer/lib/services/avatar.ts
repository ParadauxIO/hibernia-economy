import { memo } from '@/lib/cache';
import { findPlayerByUuid } from '@/lib/sql/players';

const TEN_MINUTES = 10 * 60_000;
const MAX_UNKNOWN = 500;

/** UUID -> expiry of "not in the directory". Bounded, per process, never shared. */
const unknown = new Map<string, number>();

class NotInDirectory extends Error {}

function rememberUnknown(uuid: string, now: number): void {
  unknown.delete(uuid);
  unknown.set(uuid, now + TEN_MINUTES);
  while (unknown.size > MAX_UNKNOWN) {
    const oldest = unknown.keys().next().value;
    if (oldest === undefined) break;
    unknown.delete(oldest);
  }
}

/**
 * Whether the player directory has this UUID. The avatar route fetches a head
 * only for known players. A known player is cached per UUID; an unknown UUID is
 * kept only in a small in-process list, so the shared cache cannot be filled by
 * asking about arbitrary UUIDs.
 */
export async function playerKnown(uuid: string): Promise<boolean> {
  const now = Date.now();
  const until = unknown.get(uuid);
  if (until !== undefined) {
    if (until > now) return false;
    unknown.delete(uuid);
  }
  try {
    // A producer that throws stores nothing, so only a known player is cached.
    return await memo(`avatar-player:v2:${uuid}`, TEN_MINUTES, async () => {
      if ((await findPlayerByUuid(uuid)) === null) throw new NotInDirectory();
      return true;
    });
  } catch (error) {
    if (error instanceof NotInDirectory) {
      rememberUnknown(uuid, now);
      return false;
    }
    throw error;
  }
}

/** Test seam: forget the in-process unknown list. */
export function resetPlayerKnownForTests(): void {
  unknown.clear();
}
