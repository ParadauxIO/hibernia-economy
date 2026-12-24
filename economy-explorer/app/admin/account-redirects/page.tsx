import type { ReactNode } from 'react';
import { Money, PageHeader, Section, Tag, When } from '@democracycraft/design-system';
import { EntityLink } from '@democracycraft/design-system/next';
import { DataTable, type Column } from '@democracycraft/design-system/table';
import { getViewer } from '@/lib/auth/viewer';
import { hasPermission } from '@/lib/auth/policy';
import { accountHref, playerHref } from '@/lib/entityLinks';
import { getAccountRedirectsAdmin, type AccountRedirectsAdmin, type VisibleWallet } from '@/lib/services/accountRedirects';
import { treasuryAdminConfigured } from '@/lib/treasury';
import { AdminGate } from '../_components/AdminGate';
import { RouterLink } from '../_components/table';
import styles from '../admin.module.css';
import { RemoveRedirectButton, SaveRedirectButton, type RedirectTarget } from './RedirectForms';

export const dynamic = 'force-dynamic';
export const metadata = { title: 'Account redirects' };

type Redirect = AccountRedirectsAdmin['redirects'][number];
type Clash = AccountRedirectsAdmin['clashes'][number];

const label = (name: string | null, id: number) => `${name ?? 'Unnamed account'} (#${id})`;

function Player({ uuid, name }: { uuid: string; name: string | null }) {
  return <>
    {name ? <EntityLink kind="player" href={playerHref(name, uuid)} name={name} uuid={uuid} /> : <span className="muted">No name on record</span>}
    <br /><span className="mono small">{uuid}</span>
  </>;
}

function GovernmentAccount({ id, name, archived = false }: { id: number; name: string | null; archived?: boolean }) {
  return <>
    <EntityLink kind="account" href={accountHref(id)} name={name ?? `Account #${id}`} accountType="GOVERNMENT" id={id} className={styles.wrapName} />
    {archived && <> <Tag tone="warn">Archived</Tag></>}
  </>;
}

function Wallet({ wallet }: { wallet: VisibleWallet | null }) {
  if (!wallet) return <span className="muted">None</span>;
  return <>
    <RouterLink href={accountHref(wallet.account_id)} prefetch={false}>#{wallet.account_id}</RouterLink>
    {wallet.balance !== null && <span className="dt-sub"> · <Money value={wallet.balance} /></span>}
    {wallet.archived && <> <Tag>Archived</Tag></>}
  </>;
}

/** What Vault does for this player once the redirect is gone. */
function WithoutRedirect({ redirect }: { redirect: Redirect }): ReactNode {
  if (redirect.name_clash) {
    return <p>{redirect.player_name} is also the name of an active government account. Without a redirect, Treasury refuses this player’s Vault payments until the player or the account is renamed.</p>;
  }
  if (redirect.wallet) {
    return <p>
      Vault payments go back to their personal wallet #{redirect.wallet.account_id}
      {redirect.wallet.balance !== null && <>, which holds <Money value={redirect.wallet.balance} /></>}.
    </p>;
  }
  return <p>This Minecraft account has no personal wallet. Treasury opens one the next time a plugin pays it through Vault.</p>;
}

export default async function AccountRedirectsPage() {
  const viewer = await getViewer();
  if (!hasPermission(viewer, 'account_redirects.read')) {
    return <AdminGate viewer={viewer} title="Account redirect access required" permission="account_redirects.read" />;
  }
  const { redirects, clashes, targets } = await getAccountRedirectsAdmin();
  // Changes go through the Treasury admin API; without it the page is read-only.
  const mayManage = hasPermission(viewer, 'account_redirects.manage');
  const canManage = mayManage && treasuryAdminConfigured();
  const choices: RedirectTarget[] = targets.map((t) => ({ accountId: t.account_id, label: label(t.display_name, t.account_id) }));

  // On phones only the Minecraft account and the buttons stay in a row; the other columns fold into its details.
  const clashColumns: Column<Clash>[] = [
    { key: 'player', header: 'Minecraft account', cell: (c) => <Player uuid={c.player_uuid} name={c.player_name} /> },
    { key: 'account', header: 'Government account with that name', secondary: true, cell: (c) => <GovernmentAccount id={c.account_id} name={c.account_name} /> },
    { key: 'wallet', header: 'Personal wallet', secondary: true, cell: (c) => <Wallet wallet={c.wallet} /> },
    { key: 'seen', header: 'Last seen', secondary: true, cell: (c) => <When value={c.player_last_seen} /> },
    ...(canManage ? [{
      key: 'actions', header: <span className="sr-only">Actions</span>, label: 'Actions',
      cell: (c: Clash) => <SaveRedirectButton targets={choices} player={{ uuid: c.player_uuid, name: c.player_name }} suggestedAccountId={c.account_id} />,
    }] : []),
  ];
  const redirectColumns: Column<Redirect>[] = [
    { key: 'player', header: 'Minecraft account', cell: (r) => <Player uuid={r.player_uuid} name={r.player_name} /> },
    { key: 'account', header: 'Vault pays into', secondary: true, cell: (r) => <GovernmentAccount id={r.account_id} name={r.account_name} archived={r.account_archived} /> },
    { key: 'wallet', header: 'Personal wallet', secondary: true, cell: (r) => <Wallet wallet={r.wallet} /> },
    { key: 'note', header: 'Note', secondary: true, cell: (r) => r.note ?? <span className="muted">None</span> },
    { key: 'added', header: 'Added', secondary: true, cell: (r) => <When value={r.created_at} /> },
    ...(canManage ? [{
      key: 'actions', header: <span className="sr-only">Actions</span>, label: 'Actions',
      cell: (r: Redirect) => {
        const player = { uuid: r.player_uuid, name: r.player_name };
        const account = label(r.account_name, r.account_id);
        return <span className={styles.rowActions}>
          <SaveRedirectButton targets={choices} player={player} current={{ accountId: r.account_id, accountLabel: account, note: r.note }} />
          <RemoveRedirectButton player={player} accountId={r.account_id} accountLabel={account}><WithoutRedirect redirect={r} /></RemoveRedirectButton>
        </span>;
      },
    }] : []),
  ];

  return <>
    <PageHeader title="Account redirects"
      subtitle="A redirect sends a Minecraft account’s Vault payments to a government account instead of its personal wallet. It exists for the legacy government “players” that older plugins still pay by name or UUID."
      actions={canManage ? <SaveRedirectButton targets={choices} /> : undefined} />
    <p className={styles.hint}>
      Whoever controls a redirected Minecraft account can spend from its government account through any plugin that pays with Vault.
      Treasury’s own commands and API name accounts directly and ignore redirects. Game servers apply changes within about 30 seconds.
    </p>
    {mayManage && !canManage && <p className="state-error" role="alert">
      The Treasury admin API is not configured in this environment (TREASURY_API_BASE_URL / TREASURY_ADMIN_TOKEN), so changes are unavailable.
    </p>}
    {clashes.length > 0 && <Section title="Name clashes without a redirect" divider
      description="These players share their name with an active government account, so Treasury refuses their Vault payments. A matching name does not prove the Minecraft account belongs to the government: add a redirect only when it does, otherwise rename the player or the account.">
      <DataTable id="redirect-name-clashes" label="Name clashes without a redirect" columns={clashColumns} rows={clashes} rowKey={(c) => `${c.player_uuid}:${c.account_id}`} link={RouterLink} />
    </Section>}
    <Section title="Redirects" divider
      description="A redirected account keeps its personal wallet. Vault no longer uses it, but plugins that name accounts directly still can, so it may hold money.">
      <DataTable id="account-redirects" label="Account redirects" columns={redirectColumns} rows={redirects} rowKey={(r) => r.player_uuid} link={RouterLink}
        empty={<p className="dt-empty-text">No redirects. Every Minecraft account’s Vault payments use its own personal wallet.</p>} />
    </Section>
  </>;
}
