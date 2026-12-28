import { isFeatureEnabled } from '@/lib/featureFlags';
import Link from 'next/link';
import { PageHeader, Section, TableWrap, Tag, When } from '@democracycraft/design-system';
import { EntityLink } from '@democracycraft/design-system/next';
import { getViewer } from '@/lib/auth/viewer';
import { hasPermission } from '@/lib/auth/policy';
import { accountLabel } from '@/lib/format';
import { buildMetadata } from '@/lib/metadata';
import { meGate } from '@/lib/services/me';
import { selectApiKeysForOwner } from '@/lib/sql/me';
import { listForOwner } from '@/lib/sql/webhook';
import { developerAppsAvailable } from '@/lib/developerApps/gate';
import { connectAccounts, myKeyLabels, myProprietorFirms } from '@/lib/services/developerApps';
import { IssueKeyForm, KeyActions } from './_components/Keys';
import '@/components/developerApps/developerApps.css';
import { MeGateView } from '../_components/MeGateView';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'Webhooks and API', description: 'Your {server} API keys and webhooks.', path: '/me/developer' });
}

const KEY_TYPE: Record<string, string> = { PERSONAL: 'Personal', BUSINESS: 'Business', GOVERNMENT: 'Government', SERVICE: 'Service' };

/** Read-only list of the player's API keys (never the tokens) and a summary of their webhooks (spec §8.7). Two queries. */
export default async function DeveloperPage() {
  const viewer = await getViewer();
  const gate = meGate(viewer);
  if (!gate.ok) return <MeGateView kind={gate.kind} title="Webhooks and API" />;
  const canWebhooks = hasPermission(viewer, 'webhooks.read');
  const [keys, hooks] = await Promise.all([selectApiKeysForOwner(gate.uuid), canWebhooks ? listForOwner(gate.uuid) : Promise.resolve([])]);
  const enabled = keys.some(k => k.key_type === 'GOVERNMENT') && await isFeatureEnabled('treasury.government_api_keys');
  const now = new Date();
  // Off the gate, nothing below runs and the page reads exactly as before V79.
  const apps = await developerAppsAvailable(viewer);
  const [accounts, firms, labels] = apps
    ? await Promise.all([connectAccounts(viewer), myProprietorFirms(viewer), myKeyLabels(viewer, keys.map((k) => k.key_id))])
    : [[], [], new Map<number, string>()];
  const manageable = (k: (typeof keys)[number]) => apps && (k.key_type === 'PERSONAL' ? k.issued_by_you === 1
    : k.key_type === 'BUSINESS' && firms.some((f) => f.firmId === k.firm_id));
  const multiplier = keys.find((k) => k.issued_by_you === 1 && k.rate_multiplier !== null)?.rate_multiplier ?? null;

  return <>
    <PageHeader title="Webhooks and API" subtitle="Build on the economy: API keys you issued in game or that belong to firms you own, and webhooks that notify you when money moves." />

    <Section title="API keys" description={apps
      ? <>Issue keys here or in game. A token is shown only once. Use of the API and the addresses it comes from are logged. <Link href="/docs/guides/api" prefetch={false}>Using the economy API</Link></>
      : <>Keys are issued in game and their tokens are shown only once, so they can’t be shown here. <Link href="/docs/guides/api" prefetch={false}>Using the economy API</Link></>}>
      {apps && <IssueKeyForm hasPersonal={accounts.some((a) => a.type === 'PERSONAL')} firms={firms.map((f) => ({
        firmId: f.firmId, name: f.name,
        accounts: accounts.filter((a) => a.firmId === f.firmId).map((a) => ({ accountId: a.accountId, label: `${a.name ?? 'Account'} (#${a.accountId})` })),
      }))} />}
      {keys.length === 0 ? apps ? <p className="me-empty">You have no API keys yet.</p> : <ol className="me-steps">
        <li>In game, run <code className="me-code">/treasuryapi personal issue</code> for your personal account, or <code className="me-code">/treasuryapi business issue &lt;firm&gt;</code> for a firm you own.</li>
        <li>Copy the token from chat. It is shown once and never stored.</li>
        <li>Send it as <code className="me-code">Authorization: Bearer &lt;token&gt;</code>. Keys last 180 days; rotate them through the API before then.</li>
      </ol> : <>
        <p className="me-note">
          Rate limit: {multiplier ? <>your keys share {Number(multiplier)}× the default allowance (set by an administrator)</> : 'the default allowance'}, shared across all your keys and counted per route. See the API guide for the figures.
        </p>
        <TableWrap label="Your API keys">
          <table className="data-table">
            <thead><tr>
              <th scope="col">Key</th>
              <th scope="col">Scope</th>
              <th scope="col">Issued</th>
              <th scope="col">Expires</th>
              <th scope="col">Status</th>
              {apps && <th scope="col">Actions</th>}
            </tr></thead>
            <tbody>{keys.map((k) => {
              const expired = k.expires_at < now;
              return <tr key={k.key_id}>
                <th scope="row">{k.key_type === 'GOVERNMENT' && enabled ? <Link href={`/me/developer/keys/${k.key_id}`}>#{k.key_id} · Usage and limits</Link> : '#'+k.key_id} <span className="dt-sub">{KEY_TYPE[k.key_type] ?? k.key_type}{k.issued_by_you === 0 ? ' · issued by someone else' : ''}</span>{labels.get(k.key_id) && <span className="dt-sub"> {labels.get(k.key_id)}</span>}</th>
                <td>{k.account_id !== null
                  ? <EntityLink kind="account" href={`/accounts/${k.account_id}`} name={accountLabel({ account_id: k.account_id, display_name: k.account_name, owner_name: k.account_owner_name })} id={k.account_id} />
                  : k.firm_id !== null ? <>{k.firm_name ?? `Firm #${k.firm_id}`} <span className="dt-sub">· whole firm</span></> : '—'}</td>
                <td><When value={k.issued_at} /></td>
                <td><When value={k.expires_at} /></td>
                <td>{k.revoked ? <Tag>Revoked</Tag> : expired ? <Tag tone="warn">Expired</Tag> : k.key_type === 'GOVERNMENT' && !enabled ? <Tag tone="warn">Paused</Tag> : <Tag tone="pos">Active</Tag>}</td>
                {apps && <td>{manageable(k) && <KeyActions keyId={k.key_id} label={labels.get(k.key_id) ?? ''} revoked={!!k.revoked} />}</td>}
              </tr>;
            })}</tbody>
          </table>
        </TableWrap>
        <p className="me-note">{apps ? 'You can also manage keys in Minecraft.' : 'Manage keys in Minecraft.'} See <Link href="/docs/guides/api">API commands</Link> or <Link href="/docs/guides/government-api-keys">government key instructions</Link>.</p>
      </>}
    </Section>

    {apps && <Section title="Apps" divider description="Register an app that other players and firms can connect to one of their accounts."
      actions={<><Link href="/me/developer/apps" className="btn btn-quiet" prefetch={false}>Your apps</Link><Link href="/me/apps" className="btn btn-quiet" prefetch={false}>Connected apps</Link></>} />}

    <Section title="Webhooks" divider description="A signed POST to your server for each settled transaction on your account or firm."
      actions={canWebhooks ? <Link href={'/me/developer/webhooks'} className="btn btn-quiet" prefetch={false}>Manage webhooks</Link> : undefined}>
      {!canWebhooks ? <p className="me-empty">Your roles don’t include webhooks.</p>
        : <p className="me-note">{hooks.length === 0 ? 'You have no webhooks yet.' : `${hooks.length} registered, ${hooks.filter((h) => h.active).length} active.`} <Link href="/docs/guides/webhooks" prefetch={false}>Webhooks guide</Link></p>}
    </Section>
  </>;
}
