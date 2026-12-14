import { OG_SIZE } from '@/components/entity/OgCard';
import { formatMoney } from '@/lib/money';
import { itemLabel, unguardedMarketOverview } from '@/lib/services/market';
import { count, drawCard } from '@/lib/unfurlCard';

export const dynamic = 'force-dynamic';
export const size = OG_SIZE;
export const contentType = 'image/png';
export const alt = 'Items traded at shops';

/** The item catalogue: how many items trade, and the busiest ones this week. */
export default function Image() {
  return drawCard({ eyebrow: 'ChestShop · last 7 days', title: 'Items' }, async () => {
    const { coverage, week, mostTraded } = await unguardedMarketOverview();
    if (!coverage.coveredFrom || week.items === 0) return {};
    const top = mostTraded[0];
    return {
      subtitle: mostTraded.length ? `Busiest: ${mostTraded.slice(0, 3).map((m) => itemLabel(m.item_key, m.identity)).join(', ')}` : null,
      figures: [
        { label: 'Items traded', value: count(week.items) },
        ...(top ? [{ label: `${itemLabel(top.item_key, top.identity)} volume`, value: formatMoney(top.volume, { compact: true }) }] : []),
      ],
    };
  });
}
