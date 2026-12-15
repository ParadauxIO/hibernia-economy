import { getViewer } from '@/lib/auth/viewer';
import { buildMetadata } from '@/lib/metadata';
import { Debits } from '@/components/oversight/Debits';
import { type Params } from '@/lib/services/oversight';
import { meGate } from '@/lib/services/me';
import { MeGateView } from '@/app/me/_components/MeGateView';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'Direct debits', description: 'Review direct debits activity on {server}.', path: '/me/direct-debits' });
}

export default async function Page({ searchParams }: { searchParams: Promise<Params> }) {
  const viewer = await getViewer();
  const gate = meGate(viewer);
  if (!gate.ok) return <MeGateView kind={gate.kind} title="Direct debits" />;
  return <Debits viewer={viewer} admin={false} params={await searchParams} />;
}
