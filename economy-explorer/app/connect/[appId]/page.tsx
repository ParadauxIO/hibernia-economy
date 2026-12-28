import { cookies } from 'next/headers';
import { notFound } from 'next/navigation';
import { Tag } from '@democracycraft/design-system';
import { requireLinkedViewer } from '@/lib/auth/linked';
import { CUSTOMER_PARAM, LINK_PROBLEM, isLinkToken, linkCookieName } from '@/lib/developerApps/connectLink';
import { developerAppsAvailable } from '@/lib/developerApps/gate';
import { orNotFound } from '@/lib/developerApps/page';
import { permissionText } from '@/lib/developerApps/permissions';
import { buildMetadata } from '@/lib/metadata';
import { connectAccounts, customerLink, loadConnectTarget, verifiedHosts } from '@/lib/services/developerApps';
import { isUuid } from '@/lib/util/ids';
import { ConnectForm } from './ConnectForm';
import '@/components/developerApps/developerApps.css';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  // Nothing about the app: the metadata renders before the gate.
  return buildMetadata({ title: 'Connect an app', description: 'Give an app access to one of your {server} accounts.' });
}

/**
 * The customer approval page. Rendering it changes nothing: the decision is a
 * server action. proxy.ts has already moved any link token into a cookie, and
 * next.config.ts forbids framing.
 */
export default async function ConnectPage({ params, searchParams }: {
  params: Promise<{ appId: string }>;
  searchParams: Promise<Record<string, string | string[] | undefined>>;
}) {
  const { appId } = await params;
  if (!isUuid(appId)) notFound();
  const customer = (await searchParams)[CUSTOMER_PARAM] === '1';
  const viewer = await requireLinkedViewer(`/connect/${appId}`, customer ? { [CUSTOMER_PARAM]: '1' } : {});
  if (!await developerAppsAvailable(viewer)) notFound();
  const { app, version } = await orNotFound(loadConnectTarget(viewer, appId));
  const [accounts, hosts] = await Promise.all([connectAccounts(viewer), verifiedHosts(viewer, app)]);

  const approved = app.liveVersionId !== null;
  const token = customer ? (await cookies()).get(linkCookieName(app.publicId))?.value : undefined;
  const link = isLinkToken(token) ? await customerLink(viewer, app, token) : null;
  const unavailable = app.status === 'SUSPENDED' ? 'This app is suspended and cannot be connected.'
    : !app.responsibleValid ? 'This app is paused and cannot be connected.'
    : customer && !link ? 'Your link was lost. Open the link from the app again.'
    : link && link.state !== 'open' ? LINK_PROBLEM[link.state]
    : accounts.length === 0 ? 'You have no account that can be connected.'
    : null;
  const links = [['Website', version.websiteUrl], ['Discord', version.discordUrl], ['Source code', version.sourceUrl]] as const;

  return <div className="da-connect">
    <div>
      <p className="da-hint">An app asks for access to your account</p>
      <h1>{version.name}</h1>
      <p>By {app.responsibleName ?? 'an unknown player'}{app.ownerFirmName ? `, for the firm ${app.ownerFirmName}` : ''}</p>
      {approved
        ? <><Tag tone="accent">Reviewed by staff</Tag><p className="da-hint">Staff reviewed this app’s request. That is not an endorsement or a guarantee. Connect it only if you trust who runs it.</p></>
        : <><Tag tone="warn">Not reviewed</Tag><p className="da-hint">Staff have not reviewed this app. You can connect it only because you are responsible for it.</p></>}
    </div>
    <p style={{ margin: 0 }}>{version.description}</p>
    {(links.some(([, url]) => url) || hosts.length > 0) && <ul className="da-perms">
      {links.map(([label, url]) => url && <li key={label}>{label}: <a href={url} rel="noopener noreferrer nofollow" target="_blank">{url}</a></li>)}
      {hosts.length > 0 && <li>Verified domains: {hosts.join(', ')}</li>}
      <li>Support: {version.supportContact}</li>
    </ul>}

    <section className="da-card" aria-labelledby="connect-perms">
      <h2 id="connect-perms">If you approve, it can</h2>
      <ul className="da-perms">{version.permissions.map((p) => <li key={p}>{permissionText(p).plain}</li>)}</ul>
      <p className="da-hint">Its reason: {version.permissionReason}</p>
    </section>

    {!unavailable && link?.state === 'open' && <p style={{ margin: 0 }}>
      This link connects your account to <strong>{link.customerRef}</strong> in the app.
      Continue only if you got the link from the app yourself.
    </p>}

    {unavailable ? <p className="state-warn" role="alert">{unavailable}</p>
      : <ConnectForm appId={app.publicId} appName={version.name} versionId={version.versionId} customer={customer}
          customerRef={link?.state === 'open' ? link.customerRef : undefined}
          spends={version.permissions.includes('payments.create')}
          accounts={accounts.map((a) => ({
            accountId: a.accountId,
            label: a.type === 'PERSONAL' ? `My personal account (#${a.accountId})` : `${a.firmName}: ${a.name ?? 'account'} (#${a.accountId})`,
          }))} />}
  </div>;
}
