import Link from 'next/link';
import { notFound } from 'next/navigation';
import { PageHeader, Section, Tag, When } from '@democracycraft/design-system';
import { ActivityTable, LoggingNotice, SeenAddressTable } from '@/components/admin/apps/trace';
import { Player } from '@/components/Player';
import { getViewer, type Viewer } from '@/lib/auth/viewer';
import { buildMetadata } from '@/lib/metadata';
import { KeyDetail } from '@/components/oversight/KeyDetail';
import { getKeyTrace } from '@/lib/services/appTrace';
import { pageNumber, type Params } from '@/lib/services/oversight';
import { hasPermission } from '@/lib/auth/policy';
import { isFeatureEnabled } from '@/lib/featureFlags';
import { AdminGate } from '@/app/admin/_components/AdminGate';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  // Titled for the government keys this page was built for unless the viewer can trace any key.
  const title = hasPermission(await getViewer(), 'apps.trace') ? 'API key' : 'Government API key';
  return buildMetadata({ title, description: 'Review government api key activity on {server}.', path: '/admin/api-keys' });
}

export default async function Page({ params, searchParams }: { params: Promise<{id:string}>; searchParams: Promise<Params> }) {
  const viewer = await getViewer();
  if (!hasPermission(viewer, 'api_keys.read')) return <AdminGate viewer={viewer} title="Access required" permission="api_keys.read" />;
  const id = (await params).id;
  const page = pageNumber(await searchParams);
  // apps.trace is seeded by V79, so without it nothing here reads a V79 table.
  if (!hasPermission(viewer, 'apps.trace')) return <KeyDetail viewer={viewer} admin={true} id={id} page={page} />;
  return <TracedKey viewer={viewer} id={id} page={page} />;
}

async function TracedKey({ viewer, id, page }: { viewer: Viewer; id: string; page: number }) {
  const trace = await getKeyTrace(viewer, id);
  if (!trace) notFound();
  const { key, activity, seen, seenCut, loggingOn } = trace;
  const government = key.keyType === 'GOVERNMENT' && await isFeatureEnabled('treasury.government_api_keys');
  const state = key.revoked ? 'Revoked' : key.expiresAt <= new Date() ? 'Expired' : 'Active';
  return (
    <>
      {government ? <KeyDetail viewer={viewer} admin={true} id={id} page={page} /> : (
        <PageHeader
          eyebrow={<Link href="/admin/api-keys">← API keys</Link>}
          title={`Key #${key.keyId}`}
          subtitle={key.label ?? `${key.keyType.charAt(0)}${key.keyType.slice(1).toLowerCase()} key`}
          meta={<><Tag tone={state === 'Active' ? 'pos' : 'neg'}>{state}</Tag> Owner <Player name={key.ownerName} uuid={key.ownerUuid} /> · Expires <When value={key.expiresAt} relative={false} /></>}
        />
      )}
      <Section id="key-seen" title="Seen addresses" description="Where this key's requests came from." divider>
        <LoggingNotice on={loggingOn} />
        <SeenAddressTable id="admin-key-seen" rows={seen} cut={seenCut} />
      </Section>
      <Section id="key-activity" title="Recent payments and changes" divider
        actions={<Link href={`/admin/apps/activity?type=key&q=${key.keyId}`} prefetch={false}>See all activity</Link>}>
        <LoggingNotice on={loggingOn} />
        <ActivityTable id="admin-key-activity" rows={activity.rows} transactions={hasPermission(viewer, 'transactions.read')} />
      </Section>
    </>
  );
}
