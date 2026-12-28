import Link from 'next/link';
import { PageHeader, Tag } from '@democracycraft/design-system';
import { MeGateView } from '@/app/me/_components/MeGateView';
import { developerPageViewer } from '@/lib/developerApps/page';
import { appState } from '@/lib/developerApps/status';
import { buildMetadata } from '@/lib/metadata';
import { listMyApps } from '@/lib/services/developerApps';
import '@/components/developerApps/developerApps.css';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'Your apps', description: 'Apps you have registered on {server}.', path: '/me/developer/apps' });
}

export default async function AppsPage() {
  const { viewer, gate } = await developerPageViewer();
  if (!gate.ok) return <MeGateView kind={gate.kind} title="Your apps" />;
  const apps = await listMyApps(viewer);
  return <>
    <PageHeader eyebrow={<Link href="/me/developer" prefetch={false}>Developer</Link>} title="Your apps"
      subtitle={<>Register an app, get staff approval, then let players and firms connect it to an account. <Link href="/me/developer/apps/guide" prefetch={false}>Read the guide</Link>.</>}
      actions={<Link href="/me/developer/apps/new" className="btn btn-primary" prefetch={false}>Register an app</Link>} />
    {apps.length === 0 ? <p className="me-empty">You have no apps yet.</p> : <ul className="da-list">
      {apps.map((app) => {
        const state = appState(app);
        return <li key={app.publicId}>
          <span><Link href={`/me/developer/apps/${app.publicId}`} prefetch={false}>{app.name ?? 'Untitled app'}</Link>
            {app.ownerFirmName && <span className="da-sub">Owned by {app.ownerFirmName}</span>}</span>
          <Tag tone={state.tone}>{state.text}</Tag>
        </li>;
      })}
    </ul>}
  </>;
}
