import { OG_SIZE } from '@/components/entity/OgCard';
import { formatMoney } from '@/lib/money';
import { itemLabel, unguardedMarketOverview } from '@/lib/services/market';
import { count, drawCard } from '@/lib/unfurlCard';

export const dynamic = 'force-dynamic';
export const size = OG_SIZE;
export const contentType = 'image/png';
export const alt = 'Market this week';

/** The /market headline row: trades, volume and items traded over 7 days. */
export default function Image() {
  return drawCard({ eyebrow: 'Market · last 7 days', title: 'Market' }, async () => {
    const { coverage, week, mostTraded } = await unguardedMarketOverview();
    if (!coverage.coveredFrom || week.trades === 0) return {};
    const top = mostTraded.slice(0, 3).map((m) => itemLabel(m.item_key, m.identity));
    return {
      subtitle: top.length ? `Most traded: ${top.join(', ')}` : null,
      figures: [
        { label: 'Trades', value: count(week.trades) },
        { label: 'Volume', value: formatMoney(week.volume, { compact: true }) },
        { label: 'Items traded', value: count(week.items) },
      ],
    };
  });
}
