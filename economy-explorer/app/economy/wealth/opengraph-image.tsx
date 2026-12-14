import { OG_SIZE } from '@/components/entity/OgCard';
import { wealthNow } from '@/lib/services/economy';
import { count, drawCard, pct } from '@/lib/unfurlCard';

export const dynamic = 'force-dynamic';
export const size = OG_SIZE;
export const contentType = 'image/png';
export const alt = 'Wealth concentration';

/** The wealth page's concentration row, as of now. */
export default function Image() {
  return drawCard({ eyebrow: 'Economy', title: 'Wealth' }, async () => {
    const w = await wealthNow();
    return {
      subtitle: `${count(w.holders)} personal accounts hold money`,
      figures: [
        { label: 'Gini coefficient', value: w.gini === null ? '—' : w.gini.toFixed(3) },
        { label: 'Top 1% hold', value: pct(w.top1) },
        { label: 'Top 10% hold', value: pct(w.top10) },
      ],
    };
  });
}
