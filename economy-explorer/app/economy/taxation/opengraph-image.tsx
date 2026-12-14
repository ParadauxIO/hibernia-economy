import { OG_SIZE } from '@/components/entity/OgCard';
import { formatMoney } from '@/lib/money';
import { parseRange } from '@/lib/range';
import { getTaxationDashboard } from '@/lib/services/taxation';
import { drawCard } from '@/lib/unfurlCard';

export const dynamic = 'force-dynamic';
export const size = OG_SIZE;
export const contentType = 'image/png';
export const alt = 'Tax revenue, last 30 days';

/** The taxation page's revenue row at its default range (30 days). */
export default function Image() {
  return drawCard({ eyebrow: 'Economy · last 30 days', title: 'Taxation' }, async () => {
    const { coverage, totals } = await getTaxationDashboard(parseRange({}, { defaultPreset: '30d' }).range);
    // Same rule as the page: no figures until the rollup has covered anything.
    if (!coverage.coveredFrom) return {};
    return {
      subtitle: 'Taxes and fines collected by the government',
      figures: [
        { label: 'Collected', value: formatMoney(totals.collected, { compact: true }) },
        { label: 'Fine refunds', value: formatMoney(totals.refunded, { compact: true }) },
        { label: 'Net revenue', value: formatMoney(totals.net, { compact: true }) },
      ],
    };
  });
}
