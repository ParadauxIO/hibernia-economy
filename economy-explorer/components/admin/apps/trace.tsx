import Link from 'next/link';
import { EmptyState, Tag, When } from '@democracycraft/design-system';
import { DataTable, type Column } from '@democracycraft/design-system/table';
import { Player } from '@/components/Player';
import { RouterLink } from '@/app/admin/_components/table';
import styles from '@/app/admin/admin.module.css';
import type { ActivityRow, SeenAddress } from '@/lib/sql/apiActivity';

// Tables shared by the app page, the activity search and the API key page. They
// show addresses, so only a page that has checked apps.trace renders them.

/** Said wherever activity is listed, so an empty list is not read as "nothing happened". */
export function LoggingNotice({ on }: { on: boolean }) {
  if (on) return <p className={`muted small ${styles.spaced}`}>Only requests made while activity logging was on are listed.</p>;
  return (
    <p className={`state-warn ${styles.spaced}`} role="status">
      Activity logging is off, so nothing new is being recorded. Missing entries do not mean nothing happened.
    </p>
  );
}

export function AddressLink({ ip }: { ip: string }) {
  return <Link href={`/admin/apps/activity?type=ip&q=${encodeURIComponent(ip)}`} prefetch={false} className="mono">{ip}</Link>;
}

export function ActivityTable({ id, rows, transactions }: {
  id: string;
  rows: ActivityRow[];
  /** The viewer may open transaction pages. */
  transactions: boolean;
}) {
  const columns: Column<ActivityRow>[] = [
    { key: 'at', header: 'Time', cell: (r) => <span className={styles.nowrap}><When value={r.at} time /></span> },
    { key: 'request', header: 'Request', cell: (r) => <span className="mono">{r.method} {r.route}</span> },
    { key: 'outcome', header: 'Status', cell: (r) => <Tag tone={r.outcome >= 400 ? 'neg' : 'pos'}>{r.outcome}</Tag> },
    {
      key: 'caller',
      header: 'Key or app',
      secondary: true,
      cell: (r) => (r.appPublicId
        ? <Link href={`/admin/apps/${r.appPublicId}`} prefetch={false}>{r.appName ?? 'Unnamed app'}</Link>
        : r.keyId !== null
          ? <Link href={`/admin/apps/activity?type=key&q=${r.keyId}`} prefetch={false}>Key #{r.keyId}</Link>
          : <span className="muted">Explorer</span>),
    },
    { key: 'ip', header: 'Address', secondary: true, cell: (r) => (r.sourceIp ? <AddressLink ip={r.sourceIp} /> : <span className="muted">Not known</span>) },
    { key: 'player', header: 'Player', secondary: true, cell: (r) => <Player name={r.authorityName} uuid={r.authorityUuid} /> },
    {
      key: 'txn',
      header: 'Transaction',
      secondary: true,
      cell: (r) => (r.txnId === null ? '—' : transactions ? <Link href={`/transactions/${r.txnId}`} prefetch={false}>#{r.txnId}</Link> : `#${r.txnId}`),
    },
    { key: 'agent', header: 'Client', secondary: true, optional: true, cell: (r) => r.userAgent ?? '—' },
  ];
  return <DataTable id={id} label="Request list" columns={columns} rows={rows} rowKey={(r) => r.id} link={RouterLink} density="compact"
    empty={<EmptyState title="No recorded activity" compact>Only requests made while activity logging was on are kept.</EmptyState>} />;
}

type Seen = SeenAddress & { declared?: boolean };

/** `declared` adds the column saying whether the app declared each address. */
export function SeenAddressTable({ id, rows, declared, cut }: { id: string; rows: Seen[]; declared?: boolean; cut: boolean }) {
  const columns: Column<Seen>[] = [
    { key: 'ip', header: 'Address', cell: (r) => <AddressLink ip={r.sourceIp} /> },
    ...(declared ? [{ key: 'declared', header: 'Declared', cell: (r: Seen) => <Tag tone={r.declared ? 'pos' : 'warn'}>{r.declared ? 'Declared' : 'Not declared'}</Tag> }] : []),
    { key: 'requests', header: 'Requests', numeric: true, cell: (r) => r.requests.toLocaleString('en-US') },
    { key: 'first', header: 'First seen', secondary: true, cell: (r) => <When value={r.firstSeen} time /> },
    { key: 'last', header: 'Last seen', secondary: true, cell: (r) => <When value={r.lastSeen} time /> },
  ];
  return (
    <>
      <DataTable id={id} label="Address list" columns={columns} rows={rows} rowKey={(r) => r.sourceIp} link={RouterLink} density="compact"
        empty={<EmptyState title="No addresses recorded" compact>Addresses are only recorded while activity logging is on.</EmptyState>} />
      {cut && <p className="muted small">Showing the {rows.length} most recent addresses.</p>}
    </>
  );
}
