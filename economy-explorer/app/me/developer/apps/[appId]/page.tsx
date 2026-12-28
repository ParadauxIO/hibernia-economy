import Link from 'next/link';
import { PageHeader, Section, TableWrap, Tag, When } from '@democracycraft/design-system';
import { MeGateView } from '@/app/me/_components/MeGateView';
import { CopyButton } from '@/components/entity/CopyButton';
import { developerPageViewer, orNotFound } from '@/lib/developerApps/page';
import { permissionText } from '@/lib/developerApps/permissions';
import { accountText, appState, grantState } from '@/lib/developerApps/status';
import { buildMetadata } from '@/lib/metadata';
import { loadOwnApp } from '@/lib/services/developerApps';
import type { VersionRow } from '@/lib/sql/developerApps';
import { siteUrl } from '@/lib/siteUrl';
import {
  AddAddress, AddDomain, DeleteApp, NewCredential, RemoveAddress, RevokeCredential, SubmitForReview, VerifyDomain, WebhookSettings,
} from '../_components/AppControls';
import { AppForm, EMPTY_APP, type AppFormValues } from '../_components/AppForm';
import '@/components/developerApps/developerApps.css';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'App', description: 'Manage an app on {server}.', path: '/me/developer/apps' });
}

function formValues(v: VersionRow | null): AppFormValues {
  if (!v) return EMPTY_APP;
  return {
    name: v.name, description: v.description, permissions: v.permissions, permissionReason: v.permissionReason,
    returnUrl: v.returnUrl ?? '', websiteUrl: v.websiteUrl ?? '', discordUrl: v.discordUrl ?? '', sourceUrl: v.sourceUrl ?? '',
    supportContact: v.supportContact, discordHandle: v.discordHandle, backupContact: v.backupContact, hostingProvider: v.hostingProvider,
  };
}

export default async function AppPage({ params }: { params: Promise<{ appId: string }> }) {
  const { viewer, gate } = await developerPageViewer();
  if (!gate.ok) return <MeGateView kind={gate.kind} title="App" />;
  const { appId } = await params;
  const { app, version, live, credentials, addresses, domains, webhook, deliveries, customers, activity } =
    await orNotFound(loadOwnApp(viewer, appId));

  const id = app.publicId;
  const name = version?.name ?? 'Untitled app';
  const state = appState({ status: app.status, state: version?.state ?? null, live: live !== null });
  const link = `${siteUrl()}/connect/${id}`;
  const liveCredentials = credentials.filter((c) => c.revokedAt === null);
  const revoked = credentials.length - liveCredentials.length;
  const editable = version?.state === 'DRAFT' || version?.state === 'CHANGES_REQUESTED';

  return <>
    <PageHeader eyebrow={<Link href="/me/developer/apps" prefetch={false}>Your apps</Link>} title={name}
      subtitle={app.ownerFirmName ? `Owned by ${app.ownerFirmName}` : 'Owned by you'}
      meta={<Tag tone={state.tone}>{state.text}</Tag>} />

    {app.status === 'SUSPENDED' && <p className="state-error" role="alert">Staff suspended this app{app.statusReason ? `: ${app.statusReason}` : '.'}</p>}
    {!app.responsibleValid && <p className="state-warn">This app is paused. A firm’s app works only while you are the firm’s proprietor.</p>}
    {version?.reviewNote && <p className="state-warn"><strong>Note from staff:</strong> {version.reviewNote}</p>}

    <Section title="Link for customers" description={live
      ? 'Share this link. Customers choose an account and approve there.'
      : 'Until staff approve the app, only you can use this link, on your own accounts.'}>
      <code className="da-value">{link}</code>
      <div className="da-actions"><CopyButton value={link} link label="Copy link" className="btn" /></div>
    </Section>

    <Section title="Review" divider description={version?.state === 'SUBMITTED'
      ? 'Staff are reviewing your latest changes.'
      : editable ? 'Submit the draft when it is ready. The approved version stays in force until a new one is approved.'
      : 'To change the app, edit its details below and submit again.'}>
      {editable ? <SubmitForReview appId={id} /> : <p className="me-note">There is nothing to submit.</p>}
    </Section>

    <Section title="Details" divider>
      <details open={!live && editable}>
        <summary>Edit details</summary>
        {/* No key on the version: saving an approved app makes a new one, and a remount would drop the confirmation. */}
        <AppForm appId={id} initial={formValues(version)} />
      </details>
    </Section>

    <Section title="Credentials" divider description="Your server signs in with one of these. To rotate, make a new one, switch your server over, then revoke the old one.">
      {liveCredentials.length === 0 ? <p className="me-empty">No live credentials.</p> : <ul className="da-list">
        {liveCredentials.map((c) => <li key={c.credentialId}>
          <span>Credential #{c.credentialId}<span className="da-sub">Created <When value={c.createdAt} /></span></span>
          <RevokeCredential appId={id} credentialId={c.credentialId} />
        </li>)}
      </ul>}
      {revoked > 0 && <p className="da-hint">{revoked} revoked.</p>}
      <NewCredential appId={id} full={liveCredentials.length >= 2} />
    </Section>

    <Section title="Server addresses" divider description={app.addressExempt
      ? 'Staff allow this app to make payments from any address.'
      : 'Payments are accepted only from these addresses. Reading works from anywhere. Keep the list current.'}>
      {addresses.length === 0 ? <p className="me-empty">No addresses yet.</p> : <ul className="da-list">
        {addresses.map((a) => <li key={a.addressId}>
          <span><span className="mono">{a.cidr}</span>{a.label && <span className="da-sub">{a.label}</span>}</span>
          <RemoveAddress appId={id} addressId={a.addressId} cidr={a.cidr} />
        </li>)}
      </ul>}
      <AddAddress appId={id} />
    </Section>

    <Section title="Domains" divider description="Prove you control your website. Put the code in a file at the address shown, then verify.">
      {domains.length > 0 && <ul className="da-list">
        {domains.map((d) => <li key={d.host}>
          <span>{d.host}{d.verifiedAt ? <span className="da-sub">Verified <When value={d.verifiedAt} /></span>
            : <><span className="da-sub">https://{d.host}/.well-known/hibernia-app.txt</span><code className="da-value">{d.code}</code></>}</span>
          {d.verifiedAt ? <Tag tone="pos">Verified</Tag> : <VerifyDomain appId={id} host={d.host} />}
        </li>)}
      </ul>}
      <AddDomain appId={id} />
    </Section>

    <Section title="Webhook" divider description="We POST a signed event when customers connect, change or remove access, and when your app’s status changes.">
      {webhook?.disabledAt && <p className="state-warn">Turned off after {webhook.consecutiveFailures} failed deliveries. Fix your endpoint, then save it again.</p>}
      {/* No key on the webhook: remounting it when one is created would drop the secret shown once. */}
      <WebhookSettings appId={id} webhook={webhook} />
      {deliveries.length > 0 && <TableWrap label="Recent deliveries">
        <table className="data-table">
          <thead><tr><th scope="col">Event</th><th scope="col">When</th><th scope="col">Status</th><th scope="col">Response</th></tr></thead>
          <tbody>{deliveries.map((d) => <tr key={d.eventId}>
            <th scope="row" className="mono">{d.type}</th>
            <td><When value={d.createdAt} /></td>
            <td><Tag tone={d.status === 'DELIVERED' ? 'pos' : d.status === 'FAILED' ? 'neg' : 'warn'}>{d.status === 'DELIVERED' ? 'Delivered' : d.status === 'FAILED' ? 'Failed' : 'Waiting'}</Tag></td>
            <td>{d.httpStatus ?? d.lastError ?? '—'}</td>
          </tr>)}</tbody>
        </table>
      </TableWrap>}
    </Section>

    <Section title="Connected customers" divider>
      {customers.length === 0 ? <p className="me-empty">Nobody has connected this app yet.</p> : <TableWrap label="Connected customers">
        <table className="data-table">
          <thead><tr><th scope="col">Customer</th><th scope="col">Account</th><th scope="col">Permissions</th><th scope="col">Status</th><th scope="col">Last used</th></tr></thead>
          <tbody>{customers.map((c) => {
            const s = grantState(c);
            return <tr key={c.grantId}>
              <th scope="row">{c.playerName ?? 'Unknown player'}{c.customerRef && <span className="dt-sub"> {c.customerRef}</span>}</th>
              <td>{accountText(c.accountName)} <span className="dt-sub">#{c.accountId}</span></td>
              <td>{c.permissions.map((p) => permissionText(p).label).join(', ')}</td>
              <td><Tag tone={s.tone}>{s.text}</Tag></td>
              <td>{c.lastUsedAt ? <When value={c.lastUsedAt} /> : 'Never'}</td>
            </tr>;
          })}</tbody>
        </table>
      </TableWrap>}
    </Section>

    <Section title="Recent activity" divider description="The latest payments and changes your app made.">
      {activity.length === 0 ? <p className="me-empty">Nothing recorded.</p> : <TableWrap label="Recent activity">
        <table className="data-table">
          <thead><tr><th scope="col">When</th><th scope="col">Request</th><th scope="col">Result</th><th scope="col">Transaction</th></tr></thead>
          <tbody>{activity.map((a) => <tr key={a.activityId}>
            <td><When value={a.at} /></td>
            <td className="mono">{a.method} {a.route}</td>
            <td>{a.outcome}</td>
            <td>{a.txnId ?? '—'}</td>
          </tr>)}</tbody>
        </table>
      </TableWrap>}
    </Section>

    <Section title="Delete app" divider description="Ends all customer access and credentials.">
      <DeleteApp appId={id} name={name} />
    </Section>
  </>;
}
