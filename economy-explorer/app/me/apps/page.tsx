import { PageHeader, Tag, When, Money } from '@democracycraft/design-system';
import Link from 'next/link';
import { MeGateView } from '@/app/me/_components/MeGateView';
import { developerPageViewer } from '@/lib/developerApps/page';
import { permissionText } from '@/lib/developerApps/permissions';
import { accountText, grantState } from '@/lib/developerApps/status';
import { buildMetadata } from '@/lib/metadata';
import { listMyGrants, type MyGrant } from '@/lib/services/developerApps';
import { GrantControls } from './GrantControls';
import '@/components/developerApps/developerApps.css';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'Connected apps', description: 'Apps with access to your {server} accounts.', path: '/me/apps' });
}

function GrantCard({ grant }: { grant: MyGrant }) {
  const state = grantState(grant);
  const spends = grant.permissions.includes('payments.create');
  const name = grant.appName ?? 'Untitled app';
  return <li className="da-card">
    <div className="da-actions">
      <h2>{name}</h2>
      <Tag tone={state.tone}>{state.text}</Tag>
    </div>
    <span className="da-sub">
      {grant.firmName ? `${grant.firmName}: ` : ''}{accountText(grant.accountName)} (#{grant.accountId}) · connected <When value={grant.createdAt} />
      {' '}· last used {grant.lastUsedAt ? <When value={grant.lastUsedAt} /> : 'never'}
      {grant.expiresAt && <> · ends <When value={grant.expiresAt} /></>}
    </span>
    <ul className="da-perms">{grant.permissions.map((p) => <li key={p}>{permissionText(p).plain}</li>)}</ul>
    {spends && grant.paymentLimit && grant.dailyLimit && <span>
      Up to <Money value={grant.paymentLimit} /> per payment and <Money value={grant.dailyLimit} /> per day. Spent today: <Money value={grant.spentToday} />.
    </span>}
    {state.live && grant.status === 'PENDING' && <span className="state-warn">
      Confirm in game with <code className="da-value">/treasuryapi apps confirm {grant.grantId}</code>
    </span>}
    {grant.payments.length > 0 && <div>
      <span className="field-label">Recent payments</span>
      <ul className="da-list">{grant.payments.map((p) => <li key={p.txnId}>
        <span><Link href={`/transactions/${p.txnId}`} prefetch={false}>Transaction #{p.txnId}</Link><span className="da-sub"><When value={p.at} /></span></span>
        <Money value={p.amount} />
      </li>)}</ul>
    </div>}
    {spends && grant.payments.length === 0 && grant.holdsAccount && <span className="da-hint">No recorded payments.</span>}
    {state.live && <GrantControls grantId={grant.grantId} name={name}
      limits={spends && grant.paymentLimit && grant.dailyLimit ? { payment: grant.paymentLimit, daily: grant.dailyLimit } : null} />}
  </li>;
}

export default async function ConnectedAppsPage() {
  const { viewer, gate } = await developerPageViewer();
  if (!gate.ok) return <MeGateView kind={gate.kind} title="Connected apps" />;
  const grants = await listMyGrants(viewer);
  const live = grants.filter((g) => grantState(g).live);
  const ended = grants.filter((g) => !grantState(g).live);
  return <>
    <PageHeader title="Connected apps" subtitle="Apps with access to your accounts and your firms’ accounts." />
    {live.length === 0 ? <p className="me-empty">No apps are connected.</p>
      : <ul className="da-list da-stack">{live.map((g) => <GrantCard key={g.grantId} grant={g} />)}</ul>}
    {ended.length > 0 && <details>
      <summary>Ended ({ended.length})</summary>
      <ul className="da-list da-stack">{ended.map((g) => <GrantCard key={g.grantId} grant={g} />)}</ul>
    </details>}
  </>;
}
