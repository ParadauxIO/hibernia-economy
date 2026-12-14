import { OG_SIZE } from '@/components/entity/OgCard';
import { divRound, formatMoney, sum } from '@/lib/money';
import { parseRange } from '@/lib/range';
import { itemLabel, unguardedMarketActivity } from '@/lib/services/market';
import { count, drawCard } from '@/lib/unfurlCard';

export const dynamic = 'force-dynamic';
export const size = OG_SIZE;
export const contentType = 'image/png';
export const alt = 'Market activity, last 30 days';

/** The /market/activity summary at its default range (30 days). */
export default function Image() {
  return drawCard({ eyebrow: 'Market activity · last 30 days', title: 'Market activity' }, async () => {
    const { coverage, days, top } = await unguardedMarketActivity(parseRange({}, { defaultPreset: '30d' }).range);
    const trades = days.reduce((n, d) => n + d.trades, 0);
    const volume = sum(days.map((d) => d.volume));
    if (!coverage.coveredFrom || trades === 0) return {};
    const leader = top[0];
    return {
      subtitle: leader ? `Top item by volume: ${itemLabel(leader.item_key, leader.identity)}` : null,
      figures: [
        { label: 'Trades', value: count(trades) },
        { label: 'Volume', value: formatMoney(volume, { compact: true }) },
        { label: 'Average trade', value: formatMoney(trades > 0 ? divRound(volume, trades) : 0n) },
      ],
    };
  });
}
