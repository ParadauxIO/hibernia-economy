import { beforeEach, expect, it, vi } from 'vitest';
const mocks = vi.hoisted(() => ({
  memo: vi.fn(async (_key: string, _window: number, producer: () => Promise<unknown>) => producer()),
  listAccounts: vi.fn(async () => []), countAccounts: vi.fn(async (): Promise<number> => 0),
  listPlayers: vi.fn(async () => []), countPlayers: vi.fn(async () => 0),
  getFirms: vi.fn(async () => ({ rows: [], total: 0 })),
}));
vi.mock('@/lib/cache', () => ({ memo: mocks.memo }));
vi.mock('@/lib/sql/ledger', () => ({ listAccounts: mocks.listAccounts, countAccounts: mocks.countAccounts, countAccountsByType: async () => [] }));
vi.mock('@/lib/sql/tableLookups', () => ({ findFirmNames: async () => new Map(), findFirmsByPrefix: async () => [] }));
vi.mock('@/lib/sql/players', () => ({ listPlayers: mocks.listPlayers, countPlayers: mocks.countPlayers }));
vi.mock('@/lib/services/firm', () => ({ getFirmsDirectory: mocks.getFirms }));
import { getAccountsDirectory } from '@/lib/services/accountsDirectory';
import { getPlayersDirectory } from '@/lib/services/players';
import { getFirmsDirectoryPage } from '@/lib/services/firmsDirectory';
import { accountsTable } from '@/lib/tables/accounts';
import { firmsTable } from '@/lib/tables/firms';
import { playersTable } from '@/lib/tables/players';
import { parseTableState } from '@/lib/tables/core';

beforeEach(() => vi.clearAllMocks());
const optionsFor = (prefix: string) => mocks.memo.mock.calls.filter(c => c[0].startsWith(prefix)).map(c => (c as unknown as [string, number, unknown, { persistMs?: number }?])[3]);

it('caches a typed accounts search under its normalised query with a short Redis lifetime', async () => {
  await getAccountsDirectory(parseTableState({ q: '  ab   cd ' }, accountsTable));
  await getAccountsDirectory(parseTableState({ q: 'ab cd' }, accountsTable));
  const keys = mocks.memo.mock.calls.map(c => c[0]).filter(k => k.startsWith('accounts-dir:v2:'));
  expect(keys).toHaveLength(2);
  expect(keys[0]).toBe(keys[1]);
  expect(optionsFor('accounts-dir:v2:')[0]).toEqual({ persistMs: 5 * 60_000 });
  await getAccountsDirectory(parseTableState({}, accountsTable));
  expect(optionsFor('accounts-dir:v2:')[2]).toEqual({});
});

it('caches a typed players search with a short Redis lifetime', async () => {
  await getPlayersDirectory(parseTableState({ q: 'ab' }, playersTable));
  expect(optionsFor('players-dir:v1:')[0]).toEqual({ persistMs: 5 * 60_000 });
});

it('caches the firm directory page for a typed search with a short Redis lifetime', async () => {
  await getFirmsDirectoryPage(parseTableState({ q: 'ab' }, firmsTable));
  expect(optionsFor('firms-dir-page:v1:')[0]).toEqual({ persistMs: 5 * 60_000 });
  expect(mocks.getFirms).toHaveBeenCalledOnce();
});

it('serves a page past the last one as the last page, so its query and key are bounded', async () => {
  mocks.countAccounts.mockResolvedValue(120);
  await getAccountsDirectory(parseTableState({ page: '99999' }, accountsTable));
  expect(mocks.listAccounts).toHaveBeenCalledWith(expect.objectContaining({ offset: 100, limit: 50 }));
  const keys = mocks.memo.mock.calls.map(c => c[0]).filter(k => k.startsWith('accounts-dir:v2:'));
  expect(keys[0]).toContain('page=3');
});

it('does not count first to place page one', async () => {
  await getAccountsDirectory(parseTableState({}, accountsTable));
  expect(mocks.memo.mock.calls.some(c => c[0].startsWith('accounts-dir:total:'))).toBe(false);
});
