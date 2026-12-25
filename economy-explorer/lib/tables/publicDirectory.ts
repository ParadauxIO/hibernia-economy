import type { AnyTable } from './core';

/** Remove balance queries as well as controls, so counts/order cannot reveal wealth. */
export function publicDirectoryTable<T extends AnyTable>(table: T): T {
  return {
    ...table,
    filters: Object.fromEntries(Object.entries(table.filters).filter(([key]) => key !== 'balance')),
    sorts: Object.fromEntries(Object.entries(table.sorts).filter(([key]) => key !== 'balance')),
    defaultSort: { field: 'name', dir: 'asc' },
    quick: table.quick.filter(quick => !quick.f.some(filter => filter.startsWith('balance:'))),
    legacy: {
      filterParams: Object.fromEntries(Object.entries(table.legacy.filterParams).filter(([, field]) => field !== 'balance')),
      sortParams: Object.fromEntries(Object.entries(table.legacy.sortParams).filter(([, field]) => field !== 'balance')),
    },
  };
}

/** Longest free-text search a visitor can run on a public directory. */
export const PUBLIC_QUERY_MAX = 64;

/**
 * The state a public viewer's directory page runs: the default page size and a
 * bounded search term, so a request cannot ask for a larger or longer query than
 * a link on the page can lead to. Signed-in linked players keep their own limits.
 */
export function publicDirectoryState<S extends { q: string; limit: number }>(state: S, table: { pageSize: number }): S {
  return { ...state, q: state.q.slice(0, PUBLIC_QUERY_MAX).trim(), limit: table.pageSize };
}
