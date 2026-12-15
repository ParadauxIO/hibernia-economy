import { getViewer } from '@/lib/auth/viewer';
import { buildMetadata } from '@/lib/metadata';
import { KeyDetail } from '@/components/oversight/KeyDetail';
import { pageNumber, type Params } from '@/lib/services/oversight';
import { meGate } from '@/lib/services/me';
import { MeGateView } from '@/app/me/_components/MeGateView';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'Government API key', description: 'Review government api key activity on {server}.', path: '/me/developer/keys' });
}

export default async function Page({ params, searchParams }: { params: Promise<{id:string}>; searchParams: Promise<Params> }) {
  const viewer = await getViewer();
  const gate = meGate(viewer);
  if (!gate.ok) return <MeGateView kind={gate.kind} title="Government API key" />;
  return <KeyDetail viewer={viewer} admin={false} id={(await params).id} page={pageNumber(await searchParams)} />;
}
