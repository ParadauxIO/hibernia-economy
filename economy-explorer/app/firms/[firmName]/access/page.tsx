import { notFound } from 'next/navigation';
import { hasPermission } from '@/lib/auth/access';
import { firmRoleEditPermission } from '@/lib/services/firmRoleEdit';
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
  // The editor's controls follow the platform permission, as the action does.
  // If the gate cannot be determined the page is read-only; the action itself fails.
  let canEdit = false;
  if (data.canEdit) {
    try {
      canEdit = hasPermission(viewer, await firmRoleEditPermission());
    } catch (error) {
      console.error('[firm access] could not determine the role-edit gate', error);
    }
  }
  return <>
    <FirmHeader loaded={loaded} tab="access" />
    <Editor id={firm.firm_id} data={{ ...data, canEdit }} />
  </>;
}
