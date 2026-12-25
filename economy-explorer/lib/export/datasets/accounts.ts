import 'server-only';
import { accountLabel } from '@/lib/format';
import { listAccountIds, listAccounts, listAccountsByIds, type ExplorerAccountRow } from '@/lib/sql/ledger';
import { accountsTable } from '@/lib/tables/accounts';
import { defineExport } from '../registry';
import { ROW_CAP } from '../stream';

// The accounts directory (/accounts). Public data, so any signed-in viewer may
// export it. The ordered account ids are read once, in a single query with no
// OFFSET (one more than the row cap, so the stream can tell a capped export from
// a complete one); each batch then fetches its display columns by id. Neither
// the sort nor a deep OFFSET is repeated per batch.
//
// A page-scoped export is the one page on screen, so it is read like the page.

interface IdListCursor {
  ids: number[];
  pos: number;
}

defineExport<typeof accountsTable, ExplorerAccountRow, IdListCursor>({
  id: 'accounts',
  title: 'Accounts',
  table: accountsTable,
  authorize: () => true,
  rows: async (state, cursor, { limit, scope }) => {
    if (scope === 'page') {
      return { rows: await listAccounts({ state, limit, offset: (state.page - 1) * state.limit }), next: null };
    }
    const ids = cursor?.ids ?? (await listAccountIds({ state, limit: ROW_CAP + 1 }));
    const pos = cursor?.pos ?? 0;
    const end = pos + limit;
    const rows = await listAccountsByIds(ids.slice(pos, end));
    return { rows, next: end < ids.length ? { ids, pos: end } : null };
  },
  columns: [
    { key: 'account_id', header: 'Account ID', value: (a) => a.account_id },
    { key: 'type', header: 'Type', value: (a) => a.account_type },
    { key: 'name', header: 'Name', value: (a) => accountLabel(a) },
    { key: 'owner_name', header: 'Owner', value: (a) => a.owner_name },
    { key: 'owner_uuid', header: 'Owner UUID', value: (a) => a.owner_uuid },
    { key: 'balance', header: 'Balance', value: (a) => a.balance },
    { key: 'archived', header: 'Archived', value: (a) => (a.archived ? 'yes' : 'no') },
    { key: 'created_at', header: 'Created', value: (a) => a.created_at.toISOString() },
  ],
});
