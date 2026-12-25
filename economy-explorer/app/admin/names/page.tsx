import Link from 'next/link';
import { PageHeader, Section, Tag, When } from '@democracycraft/design-system';
import { DataTable, TablePager, columnOptions, type Column } from '@democracycraft/design-system/table';
import { ExportMenuForViewer } from '@/components/ExportMenuForViewer';
import { FilterBar } from '@/components/FilterBar';
import { Player } from '@/components/Player';
import { hasPermission } from '@/lib/auth/policy';
import { getViewer } from '@/lib/auth/viewer';
import { treasuryAdminConfigured } from '@/lib/treasury';
import { auditView } from '@/lib/audit';
import { exportHrefs } from '@/lib/export/href';
import { buildMetadata } from '@/lib/metadata';
import { CLASH_ACTIONS, CLASH_KINDS, type ClashGovernment, type NameClash } from '@/lib/names/clashes';
import { getNameClashes } from '@/lib/services/names';
import { namesTable } from '@/lib/tables/names';
import { cleared, parseTableState, tableHref, withFilter, withPage, withSort, type TableState } from '@/lib/tables/core';
import { AdminGate } from '../_components/AdminGate';
import { LinkFix } from './link-fix';
import { BulkFix, NameFixes, RowFix } from './name-fixes';
import styles from '../admin.module.css';
import { MAX_BULK_FIRMS } from '@/lib/names/fixes';
import { AdminTableEmpty, RouterLink } from '../_components/table';

export const dynamic = 'force-dynamic';

export async function generateMetadata() {
  return buildMetadata({ title: 'Admin · Names', description: 'Names shared by players, firms and government accounts.', path: '/admin/names' });
}

const TABLE_ID = 'admin-names-table';
const PATH = '/admin/names';

const kindLabel = (kind: string) => CLASH_KINDS.find((k) => k.value === kind)?.label ?? kind;
const actionLabel = (action: string) => CLASH_ACTIONS.find((a) => a.value === action)?.label ?? action;

function Government({ account }: { account: ClashGovernment }) {
  return (
    <>
      <Link href={`/accounts/${account.id}`} prefetch={false}>{account.name}</Link>
      <span className="dt-sub">{` #${account.id}`}</span>
      {account.archived ? <> <Tag tone="neg">Archived</Tag></> : null}
    </>
  );
}

/** Why a fix is unavailable to this viewer, or null. */
type Reasons = Record<'rename-firm' | 'release-name', string | null>;

const columnsFor = (reasons: Reasons, canOpenRedirects: boolean, canRetire: boolean, notConfigured: string | null): Column<NameClash>[] => [
  { key: 'name', header: 'Name', sort: 'name', cell: (c) => <span className="mono">{c.name}</span> },
  // Second, so the answer is on screen without scrolling the table sideways.
  {
    key: 'action',
    header: 'Recommended action',
    sort: 'action',
    cell: (c) => (
      <>
        <Tag tone={c.action === 'review' ? 'warn' : 'accent'}>{actionLabel(c.action)}</Tag>
        {c.action === 'rename-firm' ? (
          c.suggestedName
            ? <span className="dt-sub">{' Rename to '}<span className="mono">{c.suggestedName}</span></span>
            : <span className="dt-sub"> No free name fits, staff must choose one</span>
        ) : null}
        {c.linked ? <span className="dt-sub"> Already linked</span> : c.action === 'link-identity' ? <span className="dt-sub"> Not linked yet</span> : null}
      </>
    ),
  },
  { key: 'kind', header: 'Clash', sort: 'kind', cell: (c) => kindLabel(c.kind) },
  {
    key: 'firm',
    header: 'Firm',
    cell: (c) => c.firm ? (
      <>
        <Link href={`/admin/firms/${c.firm.id}`} prefetch={false}>{c.firm.name}</Link>
        <span className="dt-sub">{` #${c.firm.id}`}</span>
        {c.firm.archived ? <> <Tag tone="neg">Disbanded</Tag></> : null}
      </>
    ) : '—',
  },
  {
    key: 'player',
    header: 'Player',
    cell: (c) => c.player ? (
      <>
        <Link href={`/admin/players/${c.player.uuid}`} prefetch={false}><Player name={c.player.name} uuid={c.player.uuid} link={false} /></Link>
        {c.sameOwner ? <> <Tag tone="warn">Owns the firm</Tag></> : null}
      </>
    ) : '—',
  },
  {
    key: 'government',
    header: 'Government account',
    cell: (c) => c.government ? (
      <>
        <Government account={c.government} />
        {c.otherGovernment ? <><span className="dt-sub">{' and '}</span><Government account={c.otherGovernment} /></> : null}
      </>
    ) : '—',
  },
  {
    key: 'fix',
    header: 'Fix',
    cell: (c) => (c.action === 'rename-firm' || c.action === 'release-name') && c.firm
      ? <RowFix rowKey={c.key} action={c.action} firmName={c.firm.name} suggestedName={c.suggestedName} disabledReason={reasons[c.action]} />
      : <LinkFix action={c.action} linked={c.linked} canOpenRedirects={canOpenRedirects} notConfigured={notConfigured}
          retire={c.kind === 'government-player' && c.player && c.government ? { key: c.key, name: c.player.name, accountId: c.government.id, mayRetire: canRetire } : undefined} />,
  },
  { key: 'accounts', header: 'Live accounts', numeric: true, secondary: true, optional: true, cell: (c) => c.firm?.liveAccounts ?? '—' },
  { key: 'shops', header: 'Active shops', numeric: true, secondary: true, optional: true, cell: (c) => c.firm?.activeShops ?? '—' },
  {
    key: 'proprietor',
    header: 'Proprietor',
    secondary: true,
    optional: true,
    cell: (c) => c.firm?.proprietorUuid ? <Player name={c.firm.proprietorName} uuid={c.firm.proprietorUuid} link={false} /> : '—',
  },
  { key: 'created', header: 'Firm created', secondary: true, optional: true, cell: (c) => c.firm?.createdAt ? <When value={c.firm.createdAt} /> : '—' },
];

export default async function AdminNamesPage({ searchParams }: { searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const viewer = await getViewer();
  if (!hasPermission(viewer, 'firm.admin.read')) return <AdminGate viewer={viewer} title="Name administration access required" permission="firm.admin.read" />;
  if (!hasPermission(viewer, 'account.admin.read')) return <AdminGate viewer={viewer} title="Name administration access required" permission="account.admin.read" />;
  await auditView(viewer, { path: PATH, targetType: 'global' });

  const state = parseTableState(await searchParams, namesTable);
  const report = await getNameClashes(viewer, state);
  const configured = treasuryAdminConfigured();
  const reasonFor = (permission: 'firm.rename' | 'firm.name.release'): string | null =>
    !configured ? 'The Treasury admin API is not configured here.' : !hasPermission(viewer, permission) ? `Needs the ${permission} permission.` : null;
  const reasons: Reasons = { 'rename-firm': reasonFor('firm.rename'), 'release-name': reasonFor('firm.name.release') };
  const canOpenRedirects = hasPermission(viewer, 'account_redirects.read');
  const columns = columnsFor(reasons, canOpenRedirects, hasPermission(viewer, 'account_redirects.manage'), configured ? null : 'The Treasury admin API is not configured here.');
  const totalPages = Math.max(1, Math.ceil(report.total / state.limit));
  const href = (s: TableState<typeof namesTable>) => tableHref(PATH, s, namesTable);
  const query = href(state).split('?')[1] ?? '';
  const actionHref = (action: string) => href(withFilter(cleared(state), { field: 'action', op: 'in', values: [action] }));

  return (
    <NameFixes>
      <PageHeader title="Names" subtitle="Players, firms and government accounts share one namespace. These names are held more than once." />

      <Section id="rule" title="The rule">
        <p>
          Players keep their name. A firm that shares a name with a player or a government account is renamed with a{' '}
          <span className="mono">-Firm</span> suffix, or, if the firm is disbanded, has its reserved name released.
          Government accounts that match a same-named player are pre-Treasury leftovers: the player is linked to the government account, then the player&apos;s name is retired.
        </p>
        <p>
          Firms can be fixed from here: <strong>Rename</strong> on a row renames a firm and its corporate account label,
          and <strong>Release</strong> releases a disbanded firm&apos;s reserved name. Every change shows a preview first,
          needs a typed confirmation, and is recorded in the audit log. <strong>Retire player name</strong> takes the name from a linked player. A player is linked to a government account in{' '}
          {canOpenRedirects ? <Link href="/admin/account-redirects" prefetch={false}>Account redirects</Link> : 'Account redirects'}.
          Settling duplicate or newly clashing government accounts cannot be done here yet; use the existing account tools.
        </p>
      </Section>

      <Section id="summary" title={`${report.all.toLocaleString('en-US')} ${report.all === 1 ? 'clash' : 'clashes'}`}>
        <ul>
          {CLASH_ACTIONS.map((a) => (
            <li key={a.value}>
              <Link href={actionHref(a.value)} prefetch={false}>{a.label}</Link>
              {`: ${report.counts[a.value].toLocaleString('en-US')}`}
            </li>
          ))}
        </ul>
        {report.truncated.length > 0 && (
          <p className="state-error" role="alert">
            {`Each query shows at most ${report.limit.toLocaleString('en-US')} rows, and this one reached it (${report.truncated.map(kindLabel).join(', ')}). There may be more clashes than listed.`}
          </p>
        )}
      </Section>

      {(report.fixable['rename-firm'] > 0 || report.fixable['release-name'] > 0) && (
        <Section id="fix-all" title="Fix the rows in this list">
          <p className="muted">
            Acts on every firm in the list as filtered now, at most {MAX_BULK_FIRMS} per request. A disabled button says why.
          </p>
          <div className={styles.row}>
            {report.fixable['rename-firm'] > 0 && <BulkFix action="rename-firm" count={report.fixable['rename-firm']} query={query} disabledReason={reasons['rename-firm']} />}
            {report.fixable['release-name'] > 0 && <BulkFix action="release-name" count={report.fixable['release-name']} query={query} disabledReason={reasons['release-name']} />}
          </div>
        </Section>
      )}

      <FilterBar
        table={namesTable}
        total={report.total}
        columns={columnOptions(columns)}
        tableId={TABLE_ID}
        exportSlot={<ExportMenuForViewer hrefs={exportHrefs('name-clashes', state, namesTable)} allDescription={`${report.total.toLocaleString('en-US')} name clashes`} />}
      />
      <DataTable
        id={TABLE_ID}
        label="Name clashes"
        columns={columns}
        rows={report.rows}
        rowKey={(c) => c.key}
        sort={state.sort}
        sortHref={(field, dir) => href(withSort(state, field, dir, namesTable))}
        link={RouterLink}
        empty={<AdminTableEmpty pathname={PATH} state={state} table={namesTable} />}
      />
      <TablePager page={Math.min(state.page, totalPages)} totalPages={totalPages} hrefFor={(p) => href(withPage(state, p))} link={RouterLink} />
    </NameFixes>
  );
}
