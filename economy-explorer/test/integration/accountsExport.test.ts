import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import mysql from 'mysql2/promise';

// Own database (DB_NAME + '_export'): the other suites reset theirs in parallel.
// Set before lib/db.ts reads it at import time.
vi.hoisted(() => {
  process.env.DB_NAME = `${process.env.DB_NAME ?? 'economy_test'}_export`;
});

import { HAS_DB, resetDb, testDbOptions } from './db';
import { db } from '@/lib/db';
import '@/lib/export/datasets/accounts';
import { getExport } from '@/lib/export/registry';
import { exportStream } from '@/lib/export/stream';
import { listAccounts } from '@/lib/sql/ledger';
import { accountsTable } from '@/lib/tables/accounts';
import { parseTableState } from '@/lib/tables/core';
import type { ExportContext } from '@/lib/export/registry';

const d = HAS_DB ? describe : describe.skip;

const state = (qs: string) => ({ ...parseTableState(new URLSearchParams(qs), accountsTable), page: 1, cursor: null });
const viewer = { anon: false, keycloakSub: 'sub-test', linked: true, minecraftUuid: 'x' } as unknown as ExportContext['viewer'];

/** Every statement the pool runs while `fn` runs. */
async function captureSql<T>(fn: () => Promise<T>): Promise<{ result: T; statements: string[] }> {
  const executor = db.getExecutor();
  const original = executor.executeQuery.bind(executor);
  const statements: string[] = [];
  const spy = vi.spyOn(executor, 'executeQuery').mockImplementation(((query: { sql: string }, ...rest: unknown[]) => {
    statements.push(query.sql);
    return (original as (...a: unknown[]) => unknown)(query, ...rest);
  }) as typeof executor.executeQuery);
  try {
    return { result: await fn(), statements };
  } finally {
    spy.mockRestore();
  }
}

async function exportAccounts(qs: string, batchSize: number): Promise<{ ids: number[]; statements: string[] }> {
  const def = getExport('accounts')!;
  const { result, statements } = await captureSql(async () => {
    const body = exportStream({ def, state: state(qs), format: 'ndjson', scope: 'all', ctx: { viewer }, batchSize });
    return await new Response(body).text();
  });
  const ids = result
    .split('\n')
    .filter(Boolean)
    .map((l) => JSON.parse(l) as { account_id?: number })
    .filter((r) => r.account_id !== undefined)
    .map((r) => Number(r.account_id));
  return { ids, statements };
}

beforeAll(async () => {
  if (!HAS_DB) return;
  const { database, ...server } = testDbOptions();
  const admin = await mysql.createConnection(server);
  try { await admin.query(`CREATE DATABASE IF NOT EXISTS \`${database}\``); }
  finally { await admin.end(); }
  await resetDb();
});

afterEach(() => vi.restoreAllMocks());

d('accounts export batches', () => {
  it.each(['', 'sort=name', 'sort=-created', 'f=type:in:personal', 'f=archived:eq:true'])(
    'returns the directory rows in directory order with no OFFSET in any batch query (%j)',
    async (qs) => {
      const expected = (await listAccounts({ state: state(qs), limit: 1000, offset: 0 })).map((r) => r.account_id);
      expect(expected.length).toBeGreaterThan(0);

      const { ids, statements } = await exportAccounts(qs, 2);

      expect(ids).toEqual(expected);
      // Several batches ran: one id-list query and one display query per batch.
      expect(statements.length).toBeGreaterThan(1);
      for (const statement of statements) expect(statement).not.toMatch(/\boffset\b/i);
    },
  );

  it('detects an OFFSET when a query carries one', async () => {
    const { statements } = await captureSql(() => listAccounts({ state: state(''), limit: 2, offset: 2 }));
    expect(statements.some((s) => /\boffset\b/i.test(s))).toBe(true);
  });
});
