import { beforeAll, describe, expect, it, vi } from 'vitest';
import mysql from 'mysql2/promise';
import { sql } from 'kysely';

// Its own database: this suite inserts ledger rows the shared seed's tests count.
vi.hoisted(() => {
  process.env.DB_NAME = `${process.env.DB_NAME ?? 'economy_test'}_txnwindow`;
});

import { CAROL, HAS_DB, resetDb, testDbOptions } from './db';
import { db, uuidToBin } from '@/lib/db';
import { listExplorerTransactions, txnIdRangeForWindow, type TxnExplorerQuery } from '@/lib/sql/ledger';
import { inPageOrder, type KeysetPage } from '@/lib/sql/keyset';
import type { KeysetCursor } from '@/lib/pagination/cursor';
import { resolveTxnQuery } from '@/lib/services/transactions';
import { parseTableState } from '@/lib/tables/core';
import { transactionsTable } from '@/lib/tables/transactions';

const DAY = 86_400_000;
const BASE = new Date('2026-03-10T00:00:00Z');
const day = (n: number, hours = 0) => new Date(BASE.getTime() + n * DAY + hours * 3_600_000);

// Account 6 is posted by every transaction; CAROL initiates them.
const SEED: { id: number; settled: Date }[] = [
  { id: 8001, settled: day(-40, 12) },
  { id: 8002, settled: day(-2, 23) },
  { id: 8003, settled: day(0) }, // exactly on the window's start
  { id: 8004, settled: day(0) }, // tie on the settlement time
  { id: 8005, settled: day(1, 9) },
  { id: 8006, settled: day(1, 8) }, // settled before the row with the lower id
  { id: 8007, settled: day(2, 8) },
  { id: 8008, settled: day(3) }, // exactly on the window's end
  { id: 8009, settled: day(3) },
  { id: 8010, settled: day(30) },
];

async function pageThrough(q: TxnExplorerQuery, limit: number): Promise<number[]> {
  const out: number[] = [];
  let cursor: KeysetCursor | null = null;
  for (let guard = 0; guard < 50; guard++) {
    const kp: KeysetPage = { cursor, direction: 'next', dir: 'desc', limit };
    const { rows: shown, more } = inPageOrder(await listExplorerTransactions(q, kp), kp);
    out.push(...shown.map((r) => r.txn_id));
    if (!more) return out;
    const last = shown[shown.length - 1]!;
    cursor = { at: last.settlement_time, id: last.txn_id };
  }
  throw new Error('paging did not finish');
}

describe.runIf(HAS_DB)('transaction explorer windows as txn id ranges', () => {
  beforeAll(async () => {
    const { database, ...server } = testDbOptions();
    const admin = await mysql.createConnection(server);
    try { await admin.query(`CREATE DATABASE IF NOT EXISTS \`${database}\``); }
    finally { await admin.end(); }
    await resetDb();
    // The shared seed's transactions carry ids that do not follow their settlement times; real ids do.
    await sql`DELETE FROM ledger_postings`.execute(db);
    await sql`DELETE FROM ledger_txns`.execute(db);
    for (const { id, settled } of SEED) {
      await sql`INSERT INTO ledger_txns (txn_id, settlement_time, trade_time, message, initiator_uuid_bin, plugin_system)
        VALUES (${id}, ${settled}, ${settled}, ${`w ${id}`}, ${uuidToBin(CAROL)}, 'window')`.execute(db);
      await sql`INSERT INTO ledger_postings (txn_id, account_id, amount) VALUES (${id}, 6, -1.00), (${id}, 3, 1.00)`.execute(db);
    }
  });

  const windows: [Date | null, Date | null][] = [
    [day(0), day(3)],
    [day(0), null],
    [null, day(1)],
    [day(1), day(2)],
    [day(-3), day(0)],
    [day(100), null],
    [null, day(-100)],
    [day(-60), day(60)],
  ];

  for (const driver of ['account', 'player'] as const) {
    it(`pages the same rows in the same order with and without the id range (${driver} driver)`, async () => {
      for (const [from, to] of windows) {
        const base: TxnExplorerQuery = driver === 'account'
          ? { accounts: [6], from, to }
          : { players: [CAROL], from, to };
        const range = from || to ? await txnIdRangeForWindow(from, to) : { txnIdFrom: null, txnIdBefore: null };
        for (const limit of [1, 2, 3, 50]) {
          const old = await pageThrough(base, limit);
          const bounded = await pageThrough({ ...base, ...range }, limit);
          expect(bounded, `${driver} ${from?.toISOString()}..${to?.toISOString()} limit ${limit}`).toEqual(old);
        }
      }
    });
  }

  it('turns a window into the ids around it, with a day of slack either side', async () => {
    // The first transaction at or after 2026-03-09 is 8003;
    // the first at or after 2026-03-14 is 8010.
    expect(await txnIdRangeForWindow(day(0), day(3))).toEqual({ txnIdFrom: 8003, txnIdBefore: 8010 });
    const farFuture = new Date('2100-01-01T00:00:00Z');
    expect(await txnIdRangeForWindow(farFuture, null)).toEqual({ txnIdFrom: Number.MAX_SAFE_INTEGER, txnIdBefore: null });
    expect(await txnIdRangeForWindow(null, farFuture)).toEqual({ txnIdFrom: null, txnIdBefore: null });
  });

  it('resolves an account filter with a settlement window to an id range, and an unwindowed one to none', async () => {
    const state = (qs: string) => parseTableState(new URLSearchParams(qs), transactionsTable(["window"]));
    const windowed = await resolveTxnQuery(state('f=account:in:6&f=settled:eq:2026-03'), day(10));
    expect(windowed.query.txnIdFrom ?? null).not.toBeNull();
    const open = await resolveTxnQuery(state('f=account:in:6'), day(10));
    expect(open.query.txnIdFrom ?? null).toBeNull();
    expect(open.query.txnIdBefore ?? null).toBeNull();
  });
});
