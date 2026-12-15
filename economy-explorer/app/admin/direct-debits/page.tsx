import { getViewer } from '@/lib/auth/viewer';
import { buildMetadata } from '@/lib/metadata';
import { Debits } from '@/components/oversight/Debits';
import { type Params } from '@/lib/services/oversight';
import { hasPermission } from '@/lib/auth/policy';
import { AdminGate } from '@/app/admin/_components/AdminGate';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'Direct debits', description: 'Review direct debits activity on {server}.', path: '/admin/direct-debits' });
}

export default async function Page({ searchParams }: { searchParams: Promise<Params> }) {
  const viewer = await getViewer();
  if (!hasPermission(viewer, 'direct_debits.read')) return <AdminGate viewer={viewer} title="Access required" permission="direct_debits.read" />;
  return <Debits viewer={viewer} admin={true} params={await searchParams} />;
}
