import Link from 'next/link';
import { PageHeader } from '@democracycraft/design-system';
import { MeGateView } from '@/app/me/_components/MeGateView';
import { developerPageViewer } from '@/lib/developerApps/page';
import { buildMetadata } from '@/lib/metadata';
import { myProprietorFirms } from '@/lib/services/developerApps';
import { AppForm, EMPTY_APP } from '../_components/AppForm';
import '@/components/developerApps/developerApps.css';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'Register an app', description: 'Register an app on {server}.', path: '/me/developer/apps/new' });
}

export default async function NewAppPage() {
  const { viewer, gate } = await developerPageViewer();
  if (!gate.ok) return <MeGateView kind={gate.kind} title="Register an app" />;
  const firms = await myProprietorFirms(viewer);
  return <>
    <PageHeader eyebrow={<Link href="/me/developer/apps" prefetch={false}>Your apps</Link>} title="Register an app"
      subtitle="Saved as a draft. Nothing is sent to staff until you submit it." />
    <AppForm initial={EMPTY_APP} firms={firms} />
  </>;
}
