import { getViewer } from '@/lib/auth/viewer';
import { buildMetadata } from '@/lib/metadata';
import { KeyDetail } from '@/components/oversight/KeyDetail';
import { pageNumber, type Params } from '@/lib/services/oversight';
import { hasPermission } from '@/lib/auth/policy';
import { AdminGate } from '@/app/admin/_components/AdminGate';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'Government API key', description: 'Review government api key activity on {server}.', path: '/admin/api-keys' });
}

export default async function Page({ params, searchParams }: { params: Promise<{id:string}>; searchParams: Promise<Params> }) {
  const viewer = await getViewer();
  if (!hasPermission(viewer, 'api_keys.read')) return <AdminGate viewer={viewer} title="Access required" permission="api_keys.read" />;
  return <KeyDetail viewer={viewer} admin={true} id={(await params).id} page={pageNumber(await searchParams)} />;
}
