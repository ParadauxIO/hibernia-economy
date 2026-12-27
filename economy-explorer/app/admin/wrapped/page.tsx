import { MetricCard, MetricRow, Num, PageHeader, Section, Tag, When } from '@democracycraft/design-system';
import { DataTable, TablePager, type Column } from '@democracycraft/design-system/table';
import Link from 'next/link';
import { getViewer } from '@/lib/auth/viewer';
import { hasPermission } from '@/lib/auth/policy';
import { getWrappedIndex, type WrappedListItem } from '@/lib/services/wrapped';
import { WRAPPED_PAGE_SIZE, parseEdition, type WrappedSort } from '@/lib/wrapped';
import { AdminGate } from '../_components/AdminGate';
import { RouterLink } from '../_components/table';
import styles from '../admin.module.css';

export const dynamic = 'force-dynamic';
export const metadata = { title: 'Admin · Treasury Wrapped' };

const SORTS: readonly WrappedSort[] = ['name', 'built', 'opened'];
type Params = Record<string, string | string[] | undefined>;
const one = (v: string | string[] | undefined) => (Array.isArray(v) ? v[0] : v);

export default async function WrappedAdminPage({ searchParams }: { searchParams: Promise<Params> }) {
  const viewer = await getViewer();
  if (!hasPermission(viewer, 'wrapped.read')) return <AdminGate viewer={viewer} title="Treasury Wrapped access required" permission="wrapped.read" />;

  const params = await searchParams;
  const q = (one(params.q) ?? '').trim().slice(0, 32);
  const sort = SORTS.find((s) => s === one(params.sort)) ?? 'name';
  const desc = one(params.dir) === 'desc';
  const page = Math.min(Math.max(1, Math.trunc(Number(one(params.page))) || 1), 100_000);
  const index = await getWrappedIndex(viewer, { edition: parseEdition(one(params.edition)), q, sort, desc, page });
  const { edition, summary, editions } = index;
  const totalPages = Math.max(1, Math.ceil(index.total / WRAPPED_PAGE_SIZE));

  const href = (over: { sort?: WrappedSort; desc?: boolean; page?: number; q?: string }) => {
    const p = new URLSearchParams();
    if (edition !== null) p.set('edition', String(edition));
    const term = over.q ?? q;
    if (term) p.set('q', term);
    p.set('sort', over.sort ?? sort);
    p.set('dir', (over.desc ?? desc) ? 'desc' : 'asc');
    if ((over.page ?? 1) > 1) p.set('page', String(over.page));
    return `/admin/wrapped?${p}` as const;
  };
  const rowHref = (r: WrappedListItem) => `/admin/wrapped/${r.uuid}?edition=${edition}` as const;

  const columns: Column<WrappedListItem>[] = [
    { key: 'name', header: 'Player', sort: 'name', cell: (r) => <>{r.name}{!r.nameKnown && <> <Tag>Name from recap</Tag></>}</> },
    { key: 'persona', header: 'Persona', cell: (r) => r.persona ?? <span className="muted">Unreadable</span> },
    { key: 'kind', header: 'Recap', cell: (r) => <Tag tone={r.short ? 'neutral' : 'accent'}>{r.short ? 'Short' : 'Full'}</Tag> },
    { key: 'txns', header: 'Transactions', secondary: true, optional: true, cell: (r) => r.transactions === null ? '' : r.transactions.toLocaleString('en-US') },
    { key: 'closing', header: 'Closing lines', secondary: true, optional: true, cell: (r) => (r.hasCaptions ? 'Written' : 'Fixed') },
    { key: 'built', header: 'Built', sort: 'built', sortFirst: 'desc', secondary: true, optional: true, cell: (r) => <When value={r.builtAt} /> },
    { key: 'opened', header: 'Opened in game', sort: 'opened', sortFirst: 'desc', secondary: true, optional: true, cell: (r) => (r.openedAt ? <When value={r.openedAt} /> : <span className="muted">Not yet</span>) },
  ];

  return (
    <>
      <PageHeader title="Treasury Wrapped" subtitle="Every player's stored year-end recap, as /treasury wrapped shows it. Read only; every view is recorded in the audit log." />

      <form method="get" action="/admin/wrapped" className={styles.row} role="search">
        <label className="field">
          <span className="field-label">Edition</span>
          <select name="edition" className="select" defaultValue={edition ?? ''}>
            {editions.map((e) => <option key={e.edition} value={e.edition}>{e.edition} ({e.recaps.toLocaleString('en-US')} recaps)</option>)}
          </select>
        </label>
        <label className="field grow">
          <span className="field-label">Player name or UUID</span>
          <input name="q" className="input" defaultValue={q} maxLength={32} autoComplete="off" spellCheck={false} placeholder="Part of a name, any case" />
        </label>
        <input type="hidden" name="sort" value={sort} />
        <input type="hidden" name="dir" value={desc ? 'desc' : 'asc'} />
        <button type="submit" className="btn btn-primary">Search</button>
      </form>

      {edition === null && <p>No recap has been stored yet. An operator stores an edition with <code>ops/wrapped</code>.</p>}

      {summary && <Section title={`${edition} edition`} description="Counted over every stored recap of the edition; refreshed every five minutes." divider>
        <MetricRow label="Edition totals">
          <MetricCard label="Recaps" value={<Num value={summary.total} />} />
          <MetricCard label="Full" value={<Num value={summary.full} />} />
          <MetricCard label="Short" value={<Num value={summary.short} />} />
          <MetricCard label="Written closing lines" value={<Num value={summary.withCaptions} />} />
          <MetricCard label="Opened in game" value={<Num value={summary.opened} />} />
        </MetricRow>
        <h3>Personas</h3>
        <ul className={styles.personaList}>
          {summary.personas.map((p) => <li key={p.persona}><Tag>{p.persona}: {p.recaps.toLocaleString('en-US')}</Tag></li>)}
        </ul>
      </Section>}

      {edition !== null && <>
        <p className="muted" aria-live="polite">
          {index.total.toLocaleString('en-US')} {index.total === 1 ? 'recap' : 'recaps'}{q ? <> matching “{q}”</> : null}.
          {q && <> <Link href={href({ q: '' })} prefetch={false}>Clear search</Link></>}
        </p>
        <DataTable
          id="admin-wrapped-table"
          label="Treasury Wrapped recaps"
          columns={columns}
          rows={index.rows}
          rowKey={(r) => r.uuid}
          rowHref={rowHref}
          rowLabel={(r) => `Read ${r.name}'s recap`}
          sort={{ field: sort, dir: desc ? 'desc' : 'asc' }}
          sortHref={(field, dir) => href({ sort: field as WrappedSort, desc: dir === 'desc' })}
          link={RouterLink}
          empty={<p className="muted">No recap matches.</p>}
        />
        <TablePager page={Math.min(page, totalPages)} totalPages={totalPages} hrefFor={(p) => href({ page: p })} link={RouterLink} />
      </>}
    </>
  );
}
