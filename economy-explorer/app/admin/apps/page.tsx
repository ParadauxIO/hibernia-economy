import Link from 'next/link';
import { EmptyState, PageHeader, Section, Tag, When } from '@democracycraft/design-system';
import { DataTable, type Column } from '@democracycraft/design-system/table';
import { Player } from '@/components/Player';
import { hasPermission } from '@/lib/auth/policy';
import { getViewer } from '@/lib/auth/viewer';
import { getAppsIndex, type Params } from '@/lib/services/developerAppsAdmin';
import type { AppListRow, QueueRow } from '@/lib/sql/developerAppsAdmin';
import { AdminGate } from '../_components/AdminGate';
import { RouterLink } from '../_components/table';
import { StatusTag } from './status';
import styles from '../admin.module.css';

export const dynamic = 'force-dynamic';
export const metadata = { title: 'Admin · Developer apps' };

export default async function AdminAppsPage({ searchParams }: { searchParams: Promise<Params> }) {
  const viewer = await getViewer();
  if (!hasPermission(viewer, 'apps.review')) return <AdminGate viewer={viewer} title="App review access required" permission="apps.review" />;
  const { queue, queueCut, apps, more, q, status, page } = await getAppsIndex(viewer, await searchParams);

  const href = (to: number) => {
    const p = new URLSearchParams();
    if (q) p.set('q', q);
    if (status) p.set('status', status);
    if (to > 1) p.set('page', String(to));
    return p.size ? `/admin/apps?${p}` as const : '/admin/apps';
  };
  const appLink = (publicId: string, name: string | null) => <Link href={`/admin/apps/${publicId}`} prefetch={false}>{name ?? 'Unnamed app'}</Link>;

  const queueColumns: Column<QueueRow>[] = [
    { key: 'name', header: 'App', cell: (r) => appLink(r.publicId, r.name) },
    { key: 'kind', header: 'Review', cell: (r) => <Tag tone={r.firstReview ? 'accent' : 'neutral'}>{r.firstReview ? 'New app' : 'Change'}</Tag> },
    { key: 'submitted', header: 'Submitted', cell: (r) => (r.submittedAt ? <When value={r.submittedAt} /> : '—') },
    { key: 'player', header: 'Responsible player', secondary: true, cell: (r) => <Player name={r.responsibleName} /> },
    { key: 'firm', header: 'Firm', secondary: true, cell: (r) => r.firmName ?? '—' },
  ];
  const columns: Column<AppListRow>[] = [
    { key: 'name', header: 'App', cell: (r) => appLink(r.publicId, r.name) },
    { key: 'status', header: 'Status', cell: (r) => <><StatusTag status={r.status} />{Boolean(r.waiting) && <> <Tag tone="accent">Waiting for review</Tag></>}{!r.approved && <> <Tag>Not approved yet</Tag></>}</> },
    { key: 'player', header: 'Responsible player', secondary: true, cell: (r) => <Player name={r.responsibleName} /> },
    { key: 'firm', header: 'Firm', secondary: true, cell: (r) => r.firmName ?? '—' },
    { key: 'created', header: 'Registered', secondary: true, optional: true, cell: (r) => <When value={r.createdAt} /> },
  ];

  return (
    <>
      <PageHeader title="Developer apps" subtitle="Review what developers have submitted and look up any registered app."
        actions={hasPermission(viewer, 'apps.trace') ? <Link href="/admin/apps/activity" prefetch={false}>Search API activity</Link> : undefined} />

      <Section id="apps-queue" className={styles.searchForm} title="Waiting for review" description="The longest waiting first.">
        <DataTable id="admin-apps-queue" label="Review queue" columns={queueColumns} rows={queue} rowKey={(r) => r.versionId} link={RouterLink}
          empty={<EmptyState title="Nothing is waiting for review" compact />} />
        {queueCut && <p className="muted small">Showing the {queue.length} longest waiting.</p>}
      </Section>

      <Section id="apps-all" title="All apps" divider>
        <form method="get" action="/admin/apps" className={`${styles.row} ${styles.searchForm}`} role="search">
          <label className={`field ${styles.grow}`}>
            <span className="field-label">App, player, firm or app id</span>
            <input name="q" className="input" defaultValue={q} maxLength={100} autoComplete="off" spellCheck={false} />
          </label>
          <label className="field">
            <span className="field-label">Status</span>
            <select name="status" className="select" defaultValue={status ?? ''}>
              <option value="">Any</option>
              <option value="ACTIVE">Active</option>
              <option value="SUSPENDED">Suspended</option>
              <option value="DELETED">Deleted</option>
            </select>
          </label>
          <button type="submit" className="btn btn-primary">Search</button>
          {(q || status) && <Link href="/admin/apps" prefetch={false}>Clear</Link>}
        </form>
        <DataTable id="admin-apps-all" label="Registered apps" columns={columns} rows={apps} rowKey={(r) => r.publicId} link={RouterLink}
          empty={<EmptyState title={q || status ? 'No app matches' : 'No apps registered yet'} compact />} />
        {(page > 1 || more) && (
          <nav className="pagination" aria-label="Apps pages">
            <span className="pagination-summary">Page {page}</span>
            <div className="pagination-controls">
              {page > 1 ? <Link href={href(page - 1)} prefetch={false} rel="prev">Previous</Link> : <span className="disabled" aria-disabled="true">Previous</span>}
              {more ? <Link href={href(page + 1)} prefetch={false} rel="next">Next</Link> : <span className="disabled" aria-disabled="true">Next</span>}
            </div>
          </nav>
        )}
      </Section>
    </>
  );
}
