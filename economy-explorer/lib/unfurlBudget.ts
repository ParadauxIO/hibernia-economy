import { createHash } from 'node:crypto';
import { redis, tenantKey, waitForRedisReady } from '@/lib/redis';

// Anonymous card renders put balances on an image anyone can fetch. To stop
// that being harvested (fetch every card, OCR it), the number of *distinct*
// pages carded per day is capped for the whole tenant. Re-fetching a card
// already carded today is free, so real unfurls (Discord fetches the same link
// many times) cost one slot. A scraper spends the day's budget on its first
// few hundred pages, and from then on every anonymous card is data-free until
// the window resets. Signed-in viewers never touch this budget.
//
// Returns {outcome, used}: outcome 2 = new page (a slot spent), 1 = repeat, 0 = exhausted.
export const UNFURL_BUDGET_SCRIPT = `
if redis.call('SISMEMBER', KEYS[1], ARGV[1]) == 1 then return {1, redis.call('SCARD', KEYS[1])} end
local used = redis.call('SCARD', KEYS[1])
if used >= tonumber(ARGV[2]) then return {0, used} end
redis.call('SADD', KEYS[1], ARGV[1])
if redis.call('PTTL', KEYS[1]) < 0 then redis.call('PEXPIRE', KEYS[1], ARGV[3]) end
return {2, used + 1}
`;

const DAY_MS = 86_400_000;
const DEFAULT_PER_DAY = 200;

type Store = { eval(script: string, keys: number, ...args: (string | number)[]): Promise<unknown> };

export interface UnfurlClaim {
  /** Render the live card. */
  allowed: boolean;
  outcome: 'new' | 'repeat' | 'exhausted' | 'unavailable';
  /** Distinct pages carded this window, when the store answered. */
  used: number | null;
  limit: number | null;
}

const OUTCOMES = new Map<number, UnfurlClaim['outcome']>([[2, 'new'], [1, 'repeat'], [0, 'exhausted']]);

/** Whether an anonymous request may render the live card for `page`. Fails closed: no Redis, no figures. */
export async function claimUnfurlCard(
  page: string,
  options: { limit?: string; store?: Store | null } = {},
): Promise<UnfurlClaim> {
  const limit = Number(options.limit ?? process.env.UNFURL_CARDS_PER_DAY ?? DEFAULT_PER_DAY);
  const unavailable = { allowed: false, outcome: 'unavailable', used: null } as const;
  if (!Number.isSafeInteger(limit) || limit < 1) return { ...unavailable, limit: null };
  const store = options.store === undefined ? redis() : options.store;
  if (!store) return { ...unavailable, limit };
  const member = createHash('sha256').update(page).digest('hex');
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    // The shared client is created on first use and fails commands while it
    // connects (no offline queue), so the first card on a fresh pod would
    // otherwise always be data-free. Wait for it within the same 2 s budget.
    const claim = async () => {
      if (options.store === undefined) await waitForRedisReady();
      return store.eval(UNFURL_BUDGET_SCRIPT, 1, tenantKey('unfurl-cards'), member, limit, DAY_MS);
    };
    const result = await Promise.race([
      claim(),
      new Promise<never>((_, reject) => { timer = setTimeout(() => reject(new Error('Unfurl budget timeout')), 2000); }),
    ]);
    if (!Array.isArray(result) || result.length !== 2) throw new Error('Invalid unfurl budget response');
    const outcome = OUTCOMES.get(Number(result[0]));
    const used = Number(result[1]);
    if (!outcome || !Number.isSafeInteger(used)) throw new Error('Invalid unfurl budget response');
    return { allowed: outcome !== 'exhausted', outcome, used, limit };
  } catch {
    return { ...unavailable, limit };
  } finally {
    clearTimeout(timer);
  }
}
