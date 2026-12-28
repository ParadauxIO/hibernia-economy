import { pendingDebits } from '@/lib/sql/oversight';
import { isFeatureEnabled } from '@/lib/featureFlags';
import './me.css';
import type { ReactNode } from 'react';
import { getViewer } from '@/lib/auth/viewer';
import { meGate } from '@/lib/services/me';
import { developerAppsAvailable } from '@/lib/developerApps/gate';
import { MeSidebar } from './_components/MeSidebar';

/**
 * The /me workspace (spec §8). The sidebar is presentation only: every page
 * runs meGate itself (permission, then anonymous, then unlinked), because a
 * layout is not re-rendered on every navigation and is not an access check.
 */
export default async function MeLayout({ children }: { children: ReactNode }) {
  const viewer = await getViewer();
  const gate = meGate(viewer);
  if (!gate.ok) return <>{children}</>;
  const [debits, apps] = await Promise.all([isFeatureEnabled('business.direct_debits'), developerAppsAvailable(viewer)]);
  return <MeSidebar apps={apps} debits={debits} pending={debits ? await pendingDebits(gate.uuid) : 0}>{children}</MeSidebar>;
}
