import Link from 'next/link';
import { notFound } from 'next/navigation';
import { DescriptionList, EmptyState, Money, PageHeader, Section, Tag, When } from '@democracycraft/design-system';
import { DataTable, type Column } from '@democracycraft/design-system/table';
import { ActivityTable, LoggingNotice, SeenAddressTable } from '@/components/admin/apps/trace';
import { VersionCompare, webLink, type CompareField } from '@/components/admin/apps/compare';
import { Player } from '@/components/Player';
import { hasPermission } from '@/lib/auth/policy';
import { getViewer } from '@/lib/auth/viewer';
import { getAppDetail, type AppDetail } from '@/lib/services/developerAppsAdmin';
import type { DeclaredAddressRow, GrantRow, VersionRow } from '@/lib/sql/developerAppsAdmin';
import { AdminGate } from '../../_components/AdminGate';
import { RouterLink } from '../../_components/table';
import { StatusTag } from '../status';
import { DecisionForm, ExemptionForm, SuspensionForm } from './controls';
import styles from '../../admin.module.css';

export const dynamic = 'force-dynamic';
export const metadata = { title: 'Admin · Developer app' };

export default async function AdminAppPage({ params }: { params: Promise<{ appId: string }> }) {
  const viewer = await getViewer();
  if (!(['apps.review', 'apps.suspend', 'apps.trace'] as const).some((p) => hasPermission(viewer, p))) {
    return <AdminGate viewer={viewer} title="App review access required" permission="apps.review" />;
  }
  const detail = await getAppDetail(viewer, (await params).appId);
  if (!detail) notFound();
  const { app, terms, domains, history, review, trace, can } = detail;
  const name = app.name ?? 'Unnamed app';

  return (
    <>
      <PageHeader
        eyebrow={hasPermission(viewer, 'apps.review') ? <Link href="/admin/apps" prefetch={false}>← Developer apps</Link> : undefined}
        title={name}
        subtitle={<span className="mono">{app.publicId}</span>}
        meta={<><StatusTag status={app.status} />{app.liveVersionId === null && <> <Tag>Not approved yet</Tag></>}</>}
      />

      <Section id="app-facts" title="Owner" className={styles.searchForm}>
        <DescriptionList items={[
          { label: 'Responsible player', value: <Player name={app.responsibleName} uuid={app.responsibleUuid} /> },
          { label: 'Owner firm', value: app.ownerFirmId === null ? 'None. The player owns the app.' : hasPermission(viewer, 'firm.admin.read')
            ? <Link href={`/admin/firms/${app.ownerFirmId}`} prefetch={false}>{app.firmName ?? `Firm ${app.ownerFirmId}`}</Link>
            : app.firmName ?? `Firm ${app.ownerFirmId}` },
          { label: 'Registered', value: <When value={app.createdAt} /> },
          { label: 'Server address rule', value: app.addressExemptReason === null
            ? 'Payments only from declared addresses'
            : <>Exempt: {app.addressExemptReason}{app.addressExemptByName && <> (by {app.addressExemptByName}{app.addressExemptAt && <>, <When value={app.addressExemptAt} /></>})</>}</> },
          ...(app.status === 'ACTIVE' ? [] : [{ label: 'Reason for status', value: app.statusReason ?? 'None given' }]),
        ]} />
        {!app.linked && <p className="state-warn">The responsible player has no linked Explorer account, so the app is paused.</p>}
        {app.ownerFirmId !== null && !app.proprietor && <p className="state-warn">The responsible player is not the active proprietor of the firm, so the app is paused.</p>}
      </Section>

      {review && <ReviewSection detail={detail} />}

      <Section id="app-terms" title="Terms accepted" divider>
        {terms.length === 0 ? <p className="muted">The developer has not accepted the terms yet.</p> : (
          <ul>{terms.map((t, i) => <li key={i}>Version {t.termsVersion} by {t.playerName ?? 'an unknown player'}, <When value={t.acceptedAt} time /></li>)}</ul>
        )}
      </Section>

      <Section id="app-domains" title="Domains" divider>
        {domains.length === 0 ? <p className="muted">No domain added.</p> : (
          <ul>{domains.map((d) => <li key={d.host}><span className="mono">{d.host}</span>{' '}
            {d.verifiedAt ? <><Tag tone="pos">Verified</Tag> <When value={d.verifiedAt} /></> : <Tag tone="warn">Not verified</Tag>}</li>)}</ul>
        )}
      </Section>

      {review && <Decisions versions={review.versions} />}

      {(can.suspend || history.length > 0) && (
        <Section id="app-suspension" title="Suspension" description={can.suspend ? 'Suspending stops every request from the app at once.' : undefined} divider>
          {history.length > 0 && <ul>{history.map((h, i) => <li key={i}>{h.type === 'app.suspended' ? 'Suspended' : 'Resumed'} by {h.actorName ?? 'staff'}, <When value={h.at} time /></li>)}</ul>}
          {can.suspend && app.status !== 'DELETED' && (
            <div className={styles.stack}>
              <SuspensionForm appId={app.publicId} suspended={app.status === 'SUSPENDED'} />
              <p className={styles.hint}>An exemption lets the app send payments from addresses it has not declared.</p>
              <ExemptionForm appId={app.publicId} exempt={app.addressExemptReason !== null} />
            </div>
          )}
        </Section>
      )}

      {trace && <TraceSection detail={detail} trace={trace} transactions={hasPermission(viewer, 'transactions.read')} />}
    </>
  );
}

function ReviewSection({ detail }: { detail: AppDetail }) {
  const { app, can } = detail;
  const { pending, approved, current } = detail.review!;
  const field = (label: string, read: (v: VersionRow) => string | null, render?: CompareField['render']): CompareField => ({
    label, approved: current && read(current), pending: pending && read(pending), ...(render ? { render } : {}),
  });
  return (
    <Section id="app-review" title={pending ? 'Version under review' : approved ? 'Approved version' : 'Latest version'}
      description={pending && !approved ? 'This app has no approved version yet.' : undefined} divider>
      {current === null && pending === null ? <p className="muted">The app has no version.</p> : (
        <VersionCompare hasApproved={current !== null} hasPending={pending !== null} fields={[
          field('Name', (v) => v.name),
          field('Description', (v) => v.description),
          field('Permissions', (v) => v.permissions.join(', ')),
          field('Why it needs them', (v) => v.permissionReason),
          field('Return URL', (v) => v.returnUrl),
          field('Website', (v) => v.websiteUrl, webLink),
          field('Discord server', (v) => v.discordUrl, webLink),
          field('Source code', (v) => v.sourceUrl, webLink),
          field('Hosting provider', (v) => v.hostingProvider),
        ]} />
      )}
      {can.own && <p className="state-warn">You are responsible for this app, so another reviewer has to decide on it.</p>}
      {can.decide && pending && <DecisionForm key={pending.versionId} appId={app.publicId} versionId={pending.versionId} />}
    </Section>
  );
}

const DECIDED: Record<string, string> = { APPROVED: 'Approved', SUPERSEDED: 'Approved, later replaced', REJECTED: 'Rejected', CHANGES_REQUESTED: 'Changes requested' };

function Decisions({ versions }: { versions: VersionRow[] }) {
  const decided = versions.filter((v) => v.reviewedAt !== null);
  return (
    <Section id="app-decisions" title="Past decisions" divider>
      {decided.length === 0 ? <p className="muted">No decision yet.</p> : (
        <ul>{decided.map((v) => <li key={v.versionId}>
          {DECIDED[v.state] ?? 'Reviewed'}: {v.name}, by {v.reviewedByName ?? 'staff'}, <When value={v.reviewedAt!} time />
          {v.reviewNote && <div className="muted">{v.reviewNote}</div>}
        </li>)}</ul>
      )}
    </Section>
  );
}

const addressColumns: Column<DeclaredAddressRow>[] = [
  { key: 'cidr', header: 'Range', cell: (a) => <span className="mono">{a.cidr}</span> },
  { key: 'state', header: 'State', cell: (a) => (a.removedAt ? <Tag>Removed</Tag> : <Tag tone="pos">Current</Tag>) },
  { key: 'label', header: 'Label', secondary: true, cell: (a) => a.label ?? '—' },
  { key: 'added', header: 'Added', secondary: true, cell: (a) => <><When value={a.addedAt} time /> by {a.addedByName ?? 'unknown'}</> },
  { key: 'removed', header: 'Removed', secondary: true, cell: (a) => (a.removedAt ? <><When value={a.removedAt} time /> by {a.removedByName ?? 'unknown'}</> : '—') },
];

const grantColumns: Column<GrantRow>[] = [
  { key: 'account', header: 'Account', cell: (g) => <Link href={`/accounts/${g.accountId}`} prefetch={false}>{g.accountName ?? `#${g.accountId}`}</Link> },
  { key: 'status', header: 'Status', cell: (g) => <Tag tone={g.status === 'ACTIVE' ? 'pos' : g.status === 'PENDING' ? 'warn' : 'neutral'}>{g.status.charAt(0) + g.status.slice(1).toLowerCase()}</Tag> },
  { key: 'approver', header: 'Approved by', secondary: true, cell: (g) => <Player name={g.approverName} /> },
  { key: 'permissions', header: 'Permissions', secondary: true, cell: (g) => g.permissions.join(', ') },
  { key: 'payment', header: 'Per payment', numeric: true, secondary: true, cell: (g) => (g.paymentLimit === null ? '—' : <Money value={g.paymentLimit} />) },
  { key: 'daily', header: 'Per day', numeric: true, secondary: true, cell: (g) => (g.dailyLimit === null ? '—' : <Money value={g.dailyLimit} />) },
  { key: 'used', header: 'Last used', secondary: true, cell: (g) => (g.lastUsedAt ? <When value={g.lastUsedAt} /> : 'Never') },
];

function TraceSection({ detail, trace, transactions }: { detail: AppDetail; trace: NonNullable<AppDetail['trace']>; transactions: boolean }) {
  const { app } = detail;
  const { current, pending } = trace.contacts;
  const field = (label: string, key: 'supportContact' | 'discordHandle' | 'backupContact' | 'websiteUrl' | 'discordUrl' | 'sourceUrl', link = false): CompareField => ({
    label, approved: current?.[key], pending: pending?.[key], ...(link ? { render: webLink } : {}),
  });
  return (
    <>
      <Section id="app-contacts" title={detail.review ? 'Contacts' : 'Contacts and links'} description="The developer typed these. The Discord handle is not verified." divider>
        {current === null && pending === null ? <p className="muted">No contacts given.</p> : (
          <VersionCompare hasApproved={current !== null} hasPending={pending !== null} fields={[
            field('Discord handle (not verified)', 'discordHandle'),
            field('Support contact', 'supportContact'),
            field('Backup contact', 'backupContact'),
            // With apps.review they are already in the version above.
            ...(detail.review ? [] : [
              field('Website', 'websiteUrl', true),
              field('Discord server', 'discordUrl', true),
              field('Source code', 'sourceUrl', true),
            ]),
          ]} />
        )}
      </Section>
      <Section id="app-declared" title="Declared addresses" description="Ranges the developer listed, including removed ones." divider>
        <DataTable id="admin-app-declared" label="Declared ranges" columns={addressColumns} rows={trace.declared} link={RouterLink} density="compact"
          rowKey={(a) => `${a.cidr}:${a.addedAt.getTime()}`} empty={<EmptyState title="No address declared" compact />} />
      </Section>
      <Section id="app-seen" title="Seen addresses" description="Where the app's requests came from." divider>
        <LoggingNotice on={trace.loggingOn} />
        <SeenAddressTable id="admin-app-seen" rows={trace.seen} declared cut={trace.seenCut} />
      </Section>
      <Section id="app-grants" title="Access grants" description="The newest 50." divider>
        <DataTable id="admin-app-grants" label="Grant list" columns={grantColumns} rows={trace.grants} rowKey={(g) => g.publicId} link={RouterLink} density="compact"
          empty={<EmptyState title="No one has granted this app access" compact />} />
      </Section>
      <Section id="app-activity" title="Recent payments and changes" divider
        actions={<Link href={`/admin/apps/activity?type=app&q=${app.publicId}`} prefetch={false}>See all activity</Link>}>
        <ActivityTable id="admin-app-activity" rows={trace.activity.rows} transactions={transactions} />
      </Section>
    </>
  );
}
