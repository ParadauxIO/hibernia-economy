/** Days in the market firms ranking window. */
export const MARKET_FIRM_RANK_DAYS = 30;

/** The ranking window as inclusive UTC days: the last `days` days up to and including today. */
export function rankingWindow(now: Date, days = MARKET_FIRM_RANK_DAYS): { from: string; to: string } {
  const day = (d: Date) => d.toISOString().slice(0, 10);
  return { from: day(new Date(now.getTime() - (days - 1) * 86_400_000)), to: day(now) };
}
