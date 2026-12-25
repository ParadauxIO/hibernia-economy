import { OG_SIZE } from '@/components/entity/OgCard';
import { summarise } from '@/lib/market/itemSeries';
import { formatMoney } from '@/lib/money';
import { parseRange } from '@/lib/range';
import { itemLabel, unguardedItemOffers, unguardedItemPage } from '@/lib/services/market';
import { priceToCents } from '@/lib/shopPrice';
import { count, drawCard } from '@/lib/unfurlCard';
import { decodeParam } from '@/lib/util/decodeParam';

export const size = OG_SIZE;
export const contentType = 'image/png';
export const alt = 'Item prices';

const KEY_RE = /^[A-Za-z0-9_:.#-]{1,64}$/;

/** The item page's headline row: what shops charge and pay, and how many trade it. Staff-only figures stay off. */
export default async function Image({ params }: { params: Promise<{ itemKey: string }> }) {
  const key = decodeParam((await params).itemKey);
  if (!KEY_RE.test(key)) return drawCard({ eyebrow: 'Item', title: 'Item not found' }, async () => ({}));
  const data = await Promise.all([
    unguardedItemPage(key, [], parseRange({}, { defaultPreset: '30d' }).range),
    unguardedItemOffers(key),
  ]).catch(() => null);
  const offer = data ? data[1].buy[0] ?? data[1].sell[0] : undefined;
  const title = itemLabel(key, data?.[0].identity ?? (offer ? { item_name: offer.item_name, material: offer.material, item_custom: offer.item_custom } : null));
  return drawCard({ eyebrow: 'Item · last 30 days', title }, async () => {
    if (!data) throw new Error('item data unavailable');
    const [page, offers] = data;
    const s = summarise(page.days, key);
    const price = (p: string | null) => (p ? formatMoney(priceToCents(p) ?? '0.00') : '—');
    const subtitle = `${count(offers.buyCount)} shops selling · ${count(offers.sellCount)} buying · ${count(s.trades)} trades`;
    if (s.trades === 0) return { subtitle };
    return {
      subtitle,
      figures: [
        { label: 'Shops charge', value: price(s.lastBuy) },
        { label: 'Shops pay', value: price(s.lastSell) },
        { label: 'Average price', value: s.avgPrice ? formatMoney(s.avgPrice) : '—' },
      ],
    };
  });
}
