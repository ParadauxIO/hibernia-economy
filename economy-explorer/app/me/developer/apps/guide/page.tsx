import Link from 'next/link';
import { MeGateView } from '@/app/me/_components/MeGateView';
import { developerPageViewer } from '@/lib/developerApps/page';
import { getGatedDoc } from '@/lib/docs';
import { buildMetadata } from '@/lib/metadata';
import { notFound } from 'next/navigation';
import '@/app/docs/docs.css';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'Developer apps guide', description: 'How to build and connect apps on {server}.', path: '/me/developer/apps/guide' });
}

/** docs/developer-apps.md, kept out of the public documentation while the feature is gated. */
export default async function GuidePage() {
  const { gate } = await developerPageViewer();
  if (!gate.ok) return <MeGateView kind={gate.kind} title="Developer apps guide" />;
  const doc = await getGatedDoc('developer-apps');
  if (!doc) notFound();
  return <>
    <p><Link href="/me/developer/apps" prefetch={false}>Back to your apps</Link></p>
    <article className="doc-prose" dangerouslySetInnerHTML={{ __html: doc.html }} />
  </>;
}
