import { OG_SIZE } from '@/components/entity/OgCard';
import { formatMoney } from '@/lib/money';
import { parseRange } from '@/lib/range';
import { clampRange, MAX_FLOW_DAYS, moneyFlowMatrix, type AccountTypeKey } from '@/lib/services/economy';
import { drawCard } from '@/lib/unfurlCard';

export const dynamic = 'force-dynamic';
export const size = OG_SIZE;
export const contentType = 'image/png';
export const alt = 'Money flow, last 30 days';

const TYPE: Record<AccountTypeKey, string> = { PERSONAL: 'Personal', BUSINESS: 'Business', GOVERNMENT: 'Government', SYSTEM: 'System' };

/** The money-flow page at its default range: total paid and the two largest flows. */
export default function Image() {
  return drawCard({ eyebrow: 'Economy · last 30 days', title: 'Money flow' }, async () => {
    const matrix = await moneyFlowMatrix(clampRange(parseRange({}, { defaultPreset: '30d' }).range, MAX_FLOW_DAYS));
    if (!matrix.coverage.coveredFrom) return {};
    return {
      subtitle: 'Money paid between account types',
      figures: [
        { label: 'Total paid', value: formatMoney(matrix.total, { compact: true }) },
        ...matrix.flows.slice(0, 2).map((f) => ({ label: `${TYPE[f.from]} → ${TYPE[f.to]}`, value: formatMoney(f.amount, { compact: true }) })),
      ],
    };
  });
}
