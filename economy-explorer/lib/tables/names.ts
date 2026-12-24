// Table schema for /admin/names (PAR-501). The list is small (a few hundred
// rows) and loaded whole, so the service filters, sorts and pages it in memory.

import { CLASH_ACTIONS, CLASH_KINDS } from '@/lib/names/clashes';
import { defineTable, type TableState } from './core';

export const namesTable = defineTable({
  id: 'admin-names',
  search: ['name'],
  searchPlaceholder: 'Search clashing names',
  filters: {
    kind: {
      label: 'Clash',
      kind: 'enum',
      options: CLASH_KINDS,
    },
    action: {
      label: 'Recommended action',
      kind: 'enum',
      options: CLASH_ACTIONS,
    },
    firm: {
      label: 'Firm state',
      kind: 'enum',
      options: [{ value: 'active', label: 'Active' }, { value: 'disbanded', label: 'Disbanded' }],
    },
    owner: {
      label: 'Firm owner',
      kind: 'enum',
      options: [{ value: 'same', label: 'Same as the player' }, { value: 'different', label: 'Different from the player' }],
    },
  },
  sorts: { name: 'Name', kind: 'Clash', action: 'Action' },
  defaultSort: 'name',
  quick: [
    { label: 'To rename', f: ['action:in:rename-firm'] },
    { label: 'To release', f: ['action:in:release-name'] },
    { label: 'Government', f: ['kind:in:government-firm,government-player,government-government'] },
  ],
  noun: { one: 'name clash', many: 'name clashes' },
  pageSize: 50,
  maxPageSize: 200,
});

export type NamesState = TableState<typeof namesTable>;
