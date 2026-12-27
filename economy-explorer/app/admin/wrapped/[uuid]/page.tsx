import { notFound } from 'next/navigation';
import { PageHeader, Section, Tag, When } from '@democracycraft/design-system';
import Link from 'next/link';
import { getViewer } from '@/lib/auth/viewer';
import { hasPermission } from '@/lib/auth/policy';
import { getWrappedDetail } from '@/lib/services/wrapped';
import { personaOf, parseEdition, prettyJson } from '@/lib/wrapped';
import { AdminGate } from '../../_components/AdminGate';
import styles from '../../admin.module.css';
import { RecapCards } from '../RecapCards';

export const dynamic = 'force-dynamic';
export const metadata = { title: 'Admin · Treasury Wrapped recap' };

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export default async function WrappedRecapPage({ params, searchParams }: {
  params: Promise<{ uuid: string }>;
  searchParams: Promise<Record<string, string | string[] | undefined>>;
}) {
  const viewer = await getViewer();
  if (!hasPermission(viewer, 'wrapped.read')) return <AdminGate viewer={viewer} title="Treasury Wrapped access required" permission="wrapped.read" />;
  const { uuid } = await params;
  const raw = (await searchParams).edition;
  const edition = parseEdition(Array.isArray(raw) ? raw[0] : raw);
  if (!UUID_RE.test(uuid) || edition === null) notFound();
  const detail = await getWrappedDetail(viewer, uuid.toLowerCase(), edition);
  if (!detail) notFound();
  const { row, recap } = detail;
  const persona = personaOf(recap);

  return (
    <>
      <PageHeader
        title={`${row.name}'s ${edition} Wrapped`}
        subtitle={persona ? `Persona: ${persona}` : 'The stored recap could not be read.'}
        actions={<Link className="btn btn-quiet" href={`/admin/wrapped?edition=${edition}`} prefetch={false}>All recaps</Link>}
      />
      <p className="muted">
        Built <When value={row.builtAt} /> · {row.openedAt ? <>opened in game <When value={row.openedAt} /></> : 'not opened in game yet'}
        {detail.rawCaptions ? <> · <Tag>Written closing lines</Tag></> : <> · <Tag>Fixed closing lines</Tag></>}
      </p>
      {recap
        ? <RecapCards recap={recap} />
        : <p>This recap is not in a format this page can draw. Treasury shows such a recap as “no recap”. The stored document is in the raw section below.</p>}
      <Section title="Raw data" description="The stored documents, for checking a figure. Staff only." divider>
        <details className={styles.raw}>
          <summary>Figures the recap was built from (facts)</summary>
          <pre>{detail.rawFacts}</pre>
        </details>
        {detail.rawCaptions && <details className={styles.raw}>
          <summary>Closing lines (captions)</summary>
          <pre>{detail.rawCaptions}</pre>
        </details>}
        <details className={styles.raw}>
          <summary>Stored recap (recap)</summary>
          <pre>{prettyJson(row.recap)}</pre>
        </details>
      </Section>
    </>
  );
}
