import { notFound } from 'next/navigation';
import { hasPermission } from '@/lib/auth/access';
import { accessSnapshot } from '@/lib/sql/firmAccess';
import { FirmHeader, loadFirm } from '../shared';
import { Editor } from './Editor';

export const dynamic = 'force-dynamic';

export default async function AccessPage({ params }: { params: Promise<{ firmName: string }> }) {
  const loaded = await loadFirm((await params).firmName, 'access');
  const { viewer, firm } = loaded;
  if (!viewer.minecraftUuid || !hasPermission(viewer, 'firm.read')) notFound();
  const data = await accessSnapshot(firm.firm_id, viewer.minecraftUuid);
  if (!data) notFound();
  return <>
    <FirmHeader loaded={loaded} tab="access" />
    <Editor id={firm.firm_id} data={data} />
  </>;
}
