import 'server-only';
import { hasPermission } from '@/lib/auth/policy';
import { CLASH_ACTIONS, CLASH_KINDS, type NameClash } from '@/lib/names/clashes';
import { listNameClashesForExport } from '@/lib/services/names';
import { namesTable } from '@/lib/tables/names';
import { defineExport } from '../registry';

// Name clashes (/admin/names), gated by the same two permissions as the page.
// The list is a few hundred rows loaded whole, so it pages by offset.

const label = (list: readonly { value: string; label: string }[], value: string) => list.find((o) => o.value === value)?.label ?? value;
const yesNo = (v: boolean | null) => (v === null ? '' : v ? 'yes' : 'no');

defineExport<typeof namesTable, NameClash, number>({
  id: 'name-clashes',
  title: 'Name clashes',
  table: namesTable,
  authorize: (viewer) => hasPermission(viewer, 'firm.admin.read') && hasPermission(viewer, 'account.admin.read'),
  rows: (state, offset, { limit, viewer }) => listNameClashesForExport(viewer, state, offset ?? (state.page - 1) * state.limit, limit),
  columns: [
    { key: 'name', header: 'Name', value: (c) => c.name },
    { key: 'kind', header: 'Clash', value: (c) => label(CLASH_KINDS, c.kind) },
    { key: 'action', header: 'Recommended action', value: (c) => label(CLASH_ACTIONS, c.action) },
    { key: 'suggested_name', header: 'Suggested name', value: (c) => c.suggestedName },
    { key: 'firm_id', header: 'Firm ID', value: (c) => c.firm?.id ?? null },
    { key: 'firm_name', header: 'Firm', value: (c) => c.firm?.name ?? null },
    { key: 'firm_disbanded', header: 'Firm disbanded', value: (c) => yesNo(c.firm ? c.firm.archived : null) },
    { key: 'firm_created_at', header: 'Firm created', value: (c) => c.firm?.createdAt?.toISOString() ?? null },
    { key: 'proprietor_uuid', header: 'Proprietor UUID', value: (c) => c.firm?.proprietorUuid ?? null },
    { key: 'proprietor_name', header: 'Proprietor', value: (c) => c.firm?.proprietorName ?? null },
    { key: 'live_accounts', header: 'Live accounts', value: (c) => c.firm?.liveAccounts ?? null },
    { key: 'active_shops', header: 'Active shops', value: (c) => c.firm?.activeShops ?? null },
    { key: 'player_uuid', header: 'Player UUID', value: (c) => c.player?.uuid ?? null },
    { key: 'player_name', header: 'Player', value: (c) => c.player?.name ?? null },
    { key: 'same_owner', header: 'Same owner', value: (c) => (c.kind === 'firm-player' ? yesNo(c.sameOwner) : '') },
    { key: 'government_id', header: 'Government account ID', value: (c) => c.government?.id ?? null },
    { key: 'government_name', header: 'Government account', value: (c) => c.government?.name ?? null },
    { key: 'government_archived', header: 'Government archived', value: (c) => yesNo(c.government ? c.government.archived : null) },
    { key: 'other_government_id', header: 'Other government account ID', value: (c) => c.otherGovernment?.id ?? null },
    { key: 'other_government_archived', header: 'Other government archived', value: (c) => yesNo(c.otherGovernment ? c.otherGovernment.archived : null) },
    { key: 'linked', header: 'Player linked', value: (c) => yesNo(c.linked) },
    { key: 'owner_is_player', header: 'Account owner is the player', value: (c) => yesNo(c.ownerIsPlayer) },
    { key: 'row_key', header: 'Row key', value: (c) => c.key },
  ],
});
