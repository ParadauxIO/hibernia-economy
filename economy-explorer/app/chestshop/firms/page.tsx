import type { AppHref } from '@/lib/routes';
import Link from 'next/link';
import { Money, PageHeader } from '@democracycraft/design-system';
import { DataTable, TablePager, type Column, type LinkComponent } from '@democracycraft/design-system/table';
import { hasPermission } from '@/lib/auth/access';
import { getViewer } from '@/lib/auth/viewer';
import { buildMetadata } from '@/lib/metadata';
import { getMarketFirms } from '@/lib/services/market';
import type { RankedMarketFirmRow } from '@/lib/sql/market';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'Market firms', description: 'Firms running shops on {server}, ranked by income over the last 30 days.', path: '/chestshop/firms' });
}

const PAGE_SIZE = 50;
const RouterLink: LinkComponent<AppHref> = Link;

/**
 * Firms with ChestShop activity, ranked by income over the last 30 days. The
 * ranking is public; the income and per-firm sales figures are financial
 * drilldown, so only viewers with market.figures.read see the numbers.
 */
export default async function MarketFirmsPage({ searchParams }: { searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const sp = await searchParams;
  const requested = Math.max(1, Math.min(10_000, Number.parseInt(typeof sp.page === 'string' ? sp.page : '1', 10) || 1));
  // The first page is cached and carries the total, so a page past the last one
  // never runs (or caches) a ranking query of its own.
  const [viewer, first] = await Promise.all([getViewer(), getMarketFirms(PAGE_SIZE, 0)]);
  const page = Math.min(requested, Math.max(1, Math.ceil(first.total / PAGE_SIZE)));
  const { firms, total } = page === 1 ? first : await getMarketFirms(PAGE_SIZE, (page - 1) * PAGE_SIZE);
  const figures = hasPermission(viewer, 'market.figures.read');
  const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));
  const columns: Column<RankedMarketFirmRow>[] = [
    { key: 'rank', header: '#', numeric: true, cell: (_f, i) => ((page - 1) * PAGE_SIZE + i + 1).toLocaleString('en-US') },
    { key: 'firm', header: 'Firm', cell: (f) => <>{f.display_name ?? `Firm #${f.firm_id}`}<span className="dt-sub">{` #${f.firm_id}`}</span></> },
    ...(figures ? [
      { key: 'income', header: 'Income, last 30 days', numeric: true, cell: (f: RankedMarketFirmRow) => <Money value={f.income} /> },
      { key: 'sales', header: 'Sales', numeric: true, secondary: true, cell: (f: RankedMarketFirmRow) => f.sale_count.toLocaleString('en-US') },
      { key: 'qty', header: 'Items', numeric: true, secondary: true, cell: (f: RankedMarketFirmRow) => f.total_quantity.toLocaleString('en-US') },
      { key: 'volume', header: 'Sales volume, all time', numeric: true, cell: (f: RankedMarketFirmRow) => <Money value={f.total_volume} /> },
    ] : []),
  ];
  return <>
    <PageHeader title="Market firms" subtitle={`${total.toLocaleString('en-US')} firms have run shops, ranked by their income over the last 30 days.${figures ? '' : ' Sales figures are visible to staff.'}`} />
    <DataTable id="market-firms" label="Market firms" columns={columns} rows={firms} rowKey={(f) => f.firm_id}
      rowHref={(f) => `/chestshop/firms/${f.firm_id}`} link={RouterLink} empty={<p className="dt-empty-text">No firms have traded yet.</p>} />
    <TablePager page={Math.min(page, totalPages)} totalPages={totalPages} hrefFor={(p) => (p > 1 ? `/chestshop/firms?page=${p}` : '/chestshop/firms')} link={RouterLink} />
  </>;
}
