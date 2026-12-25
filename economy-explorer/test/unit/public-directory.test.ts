import { expect, it } from 'vitest';
import { accountsTable } from '@/lib/tables/accounts';
import { firmsTable } from '@/lib/tables/firms';
import { parseTableState } from '@/lib/tables/core';
import { PUBLIC_QUERY_MAX, publicDirectoryState, publicDirectoryTable } from '@/lib/tables/publicDirectory';

it.each([accountsTable, firmsTable])('removes balance controls and ignores crafted balance queries for $id', table => {
  const publicTable = publicDirectoryTable(table);
  expect(publicTable.filters).not.toHaveProperty('balance');
  expect(publicTable.sorts).not.toHaveProperty('balance');
  expect(publicTable.quick.some(q => q.f.some(f => f.startsWith('balance:')))).toBe(false);
  for (const sort of ['balance', '-balance']) {
    const state = parseTableState({ sort, f: 'balance:gt:10000' }, publicTable);
    expect(state.sort).toEqual({ field: 'name', dir: 'asc' });
    expect(state.filters).toEqual([]);
  }
  expect(table.filters).toHaveProperty('balance');
  expect(table.sorts).toHaveProperty('balance');
});

import { playersTable } from '@/lib/tables/players';

it.each([accountsTable, firmsTable, playersTable])('runs a public viewer on the default page size and a bounded search for $id', table => {
  const parsed = parseTableState({ q: 'a'.repeat(150), limit: String(table.maxPageSize) }, table);
  expect(parsed.limit).toBe(table.maxPageSize);
  const state = publicDirectoryState(parsed, table);
  expect(state.limit).toBe(table.pageSize);
  expect(state.q).toHaveLength(PUBLIC_QUERY_MAX);
  expect(publicDirectoryState({ ...parsed, q: 'ab' }, table).q).toBe('ab');
});
