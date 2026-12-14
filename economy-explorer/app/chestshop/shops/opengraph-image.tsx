import { OG_SIZE } from '@/components/entity/OgCard';
import { itemLabel, unguardedMarketOverview, unguardedShopCount } from '@/lib/services/market';
import { count, drawCard } from '@/lib/unfurlCard';

export const dynamic = 'force-dynamic';
export const size = OG_SIZE;
export const contentType = 'image/png';
export const alt = 'Shop finder';

/** The shop finder: how many shops are listed, and the newest listing. */
export default function Image() {
  return drawCard({ eyebrow: 'ChestShop', title: 'Find shops' }, async () => {
    const [shops, { newest }] = await Promise.all([unguardedShopCount(), unguardedMarketOverview()]);
    const latest = newest[0];
    return {
      subtitle: latest ? `Newest listing: ${itemLabel(latest.item_key, { item_name: latest.item_name, material: latest.material, item_custom: latest.item_custom })}` : null,
      figures: [{ label: 'Shops listed', value: count(shops) }],
    };
  });
}
