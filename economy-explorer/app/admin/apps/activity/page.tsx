import Link from 'next/link';
import { EmptyState, PageHeader, Section, Tag, When } from '@democracycraft/design-system';
import { DataTable, type Column } from '@democracycraft/design-system/table';
import { ActivityTable, LoggingNotice } from '@/components/admin/apps/trace';
import { Player } from '@/components/Player';
import { hasPermission } from '@/lib/auth/policy';
import { getViewer } from '@/lib/auth/viewer';
import { searchActivity, SEARCH_TYPES } from '@/lib/services/appTrace';
import type { Params } from '@/lib/services/developerAppsAdmin';
import type { AddressUser, SharedKey } from '@/lib/sql/apiActivity';
import { AdminGate } from '../../_components/AdminGate';
import { RouterLink } from '../../_components/table';
import styles from '../../admin.module.css';

export const dynamic = 'force-dynamic';
export const metadata = { title: 'Admin · API activity' };

export default async function ApiActivityPage({ searchParams }: { searchParams: Promise<Params> }) {
  const viewer = await getViewer();
  if (!hasPermission(viewer, 'apps.trace')) return <AdminGate viewer={viewer} title="Tracing access required" permission="apps.trace" />;
  const { type, term, loggingOn, result, error, addressUsers, addressUsersCut, sharedKeys } = await searchActivity(viewer, await searchParams);
  const keyLinks = hasPermission(viewer, 'api_keys.read');
  const keyLink = (id: number) => <Link href={keyLinks ? `/admin/api-keys/${id}` : `/admin/apps/activity?type=key&q=${id}`} prefetch={false}>Key #{id}</Link>;
  const href = (cursor: { before?: string; after?: string }) =>
    `/admin/apps/activity?${new URLSearchParams({ type, q: term, ...cursor })}` as const;

  const userColumns: Column<AddressUser>[] = [
    { key: 'who', header: 'Key or app', cell: (u) => (u.type === 'KEY' ? keyLink(u.id) : u.appPublicId
      ? <Link href={`/admin/apps/${u.appPublicId}`} prefetch={false}>{u.appName ?? 'Unnamed app'}</Link>
      : `App ${u.id}`) },
    { key: 'kind', header: 'Kind', cell: (u) => <Tag>{u.type === 'KEY' ? 'API key' : 'App'}</Tag> },
    { key: 'player', header: 'Player', cell: (u) => <Player name={u.playerName} /> },
    { key: 'requests', header: 'Requests', numeric: true, secondary: true, cell: (u) => u.requests.toLocaleString('en-US') },
    { key: 'first', header: 'First seen', secondary: true, cell: (u) => <When value={u.firstSeen} time /> },
    { key: 'last', header: 'Last seen', secondary: true, cell: (u) => <When value={u.lastSeen} time /> },
  ];
  const sharedColumns: Column<SharedKey>[] = [
    { key: 'key', header: 'Key', cell: (k) => keyLink(k.keyId) },
    { key: 'owner', header: 'Owner', cell: (k) => <Player name={k.ownerName} /> },
    { key: 'addresses', header: 'Addresses', numeric: true, cell: (k) => k.addresses },
    { key: 'requests', header: 'Requests', numeric: true, secondary: true, cell: (k) => Number(k.requests).toLocaleString('en-US') },
    { key: 'last', header: 'Last seen', secondary: true, cell: (k) => <When value={k.lastSeen} time /> },
  ];

  return (
    <>
      <PageHeader title="API activity" subtitle="Payments and other changes made through the API, and the addresses behind them. Every view is recorded in the audit log." />
      <LoggingNotice on={loggingOn} />

      <form method="get" action="/admin/apps/activity" className={styles.row} role="search">
        <label className="field">
          <span className="field-label">Search by</span>
          <select name="type" className="select" defaultValue={type} key={type}>
            {SEARCH_TYPES.map((t) => <option key={t.value} value={t.value}>{t.label}</option>)}
          </select>
        </label>
        <label className={`field ${styles.grow}`}>
          <span className="field-label">Address, player, app, key or transaction</span>
          <input name="q" className="input" defaultValue={term} key={term} required maxLength={64} autoComplete="off" spellCheck={false} />
        </label>
        <button type="submit" className="btn btn-primary">Search</button>
        {term && <Link href="/admin/apps/activity" prefetch={false}>Clear</Link>}
      </form>

      {error && <p role="alert" className="state-error">{error}</p>}

      {addressUsers && (
        <Section id="activity-address" title="Keys and apps seen on this address" description="Reads count here too.">
          <p className="state-warn">Hosting providers often share one address between many customers. A match is not proof that two keys or apps belong to the same person.</p>
          <DataTable id="admin-address-users" label="Keys and apps seen on this address" columns={userColumns} rows={addressUsers}
            rowKey={(u) => `${u.type}:${u.id}`} link={RouterLink} density="compact"
            empty={<EmptyState title="No key or app recorded on this address" compact />} />
          {addressUsersCut && <p className="muted small">Showing the {addressUsers.length} most recent.</p>}
        </Section>
      )}

      {result && (
        <Section id="activity-results" title="Payments and changes" description={type === 'player' ? 'As key owner, grant approver or acting player. Newest first.' : 'Newest first.'} divider>
          <ActivityTable id="admin-activity" rows={result.rows} transactions={hasPermission(viewer, 'transactions.read')} />
          {(result.newerThan || result.olderThan) && (
            <nav className="pagination" aria-label="Pagination">
              <span className="pagination-summary" />
              <div className="pagination-controls">
                {result.newerThan ? <Link href={href({ after: result.newerThan })} prefetch={false} rel="prev">Newer</Link> : <span className="disabled" aria-disabled="true">Newer</span>}
                {result.olderThan ? <Link href={href({ before: result.olderThan })} prefetch={false} rel="next">Older</Link> : <span className="disabled" aria-disabled="true">Older</span>}
              </div>
            </nav>
          )}
        </Section>
      )}

      {sharedKeys && (
        <Section id="activity-shared" title="Keys seen on several addresses" description="The 50 keys used from the most addresses. A move to a new host also shows up here." divider>
          <DataTable id="admin-shared-keys" label="Keys seen on several addresses" columns={sharedColumns} rows={sharedKeys}
            rowKey={(k) => k.keyId} link={RouterLink} density="compact"
            empty={<EmptyState title="No key has been seen on more than one address" compact>Addresses are only recorded while activity logging is on.</EmptyState>} />
        </Section>
      )}
    </>
  );
}
