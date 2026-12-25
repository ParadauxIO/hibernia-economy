import 'server-only';
import { sql } from 'kysely';
import { db, binToUuid, uuidToBin } from '@/lib/db';
import type { NameHolder } from '@/lib/names/fixes';

// Name-clash queries (PAR-501): one shared namespace for players, firms and
// government accounts. Read-only, Kysely, every value bound.
//
// What holds a name:
//   * a player: economy_players.current_name, except placeholder rows
//     (current_name = HEX(player_uuid_bin));
//   * a firm: firm.display_name while reserved (reserved_display_name IS NOT
//     NULL, which is NULL only for an archived firm whose name was released);
//   * a government account: accounts.display_name, archived ones included.
// PERSONAL, BUSINESS and SYSTEM account labels and shop aliases are not in the
// namespace.
//
// Each clash query is driven from the small side and joins on a plain column
// equal to a plain column, so it uses uq_economy_players_name (name_lower),
// uq_firm_reserved_display_name or idx_accounts_type_name. Do not wrap the
// indexed side in LOWER() or TRIM(): the columns are utf8mb4_unicode_ci already,
// and a function turns each lookup into a scan. No ledger table is joined.

/** The most rows each clash query returns. */
export const CLASH_LIMIT = 1000;

/** Ids per IN (...) list in the follow-up lookups. */
const CHUNK = 500;

function chunks<T>(items: readonly T[], size = CHUNK): T[][] {
  const out: T[][] = [];
  for (let i = 0; i < items.length; i += size) out.push(items.slice(i, i + size));
  return out;
}

export interface ClashQueryResult<R> {
  rows: R[];
  /** The query hit CLASH_LIMIT, so more rows may exist. */
  truncated: boolean;
}

function result<R>(rows: R[]): ClashQueryResult<R> {
  return { rows, truncated: rows.length >= CLASH_LIMIT };
}

export interface FirmPlayerClash {
  firmId: number;
  firmName: string;
  firmArchived: boolean;
  playerUuid: string;
  playerName: string;
}

/** 1. A reserved firm name that a real player also holds. */
export async function listFirmPlayerClashes(): Promise<ClashQueryResult<FirmPlayerClash>> {
  const r = await sql<{ firm_id: number; firm_name: string; firm_archived: number; player_uuid: Buffer; player_name: string }>`
    SELECT f.firm_id, f.display_name AS firm_name, f.is_archived AS firm_archived,
           p.player_uuid_bin AS player_uuid, p.current_name AS player_name
    FROM firm f
    JOIN economy_players p ON p.name_lower = f.display_name
    WHERE f.reserved_display_name IS NOT NULL
      AND p.current_name <> HEX(p.player_uuid_bin)
    ORDER BY f.firm_id, p.player_uuid_bin
    LIMIT ${CLASH_LIMIT}
  `.execute(db);
  return result(r.rows.map((x) => ({
    firmId: Number(x.firm_id),
    firmName: x.firm_name,
    firmArchived: Number(x.firm_archived) === 1,
    playerUuid: binToUuid(x.player_uuid),
    playerName: x.player_name,
  })));
}

export interface GovernmentFirmClash {
  accountId: number;
  accountName: string;
  accountArchived: boolean;
  firmId: number;
  firmName: string;
  firmArchived: boolean;
}

/** 2. A government account name that a reserved firm name also holds. */
export async function listGovernmentFirmClashes(): Promise<ClashQueryResult<GovernmentFirmClash>> {
  const r = await sql<{ account_id: number; account_name: string; account_archived: number; firm_id: number; firm_name: string; firm_archived: number }>`
    SELECT a.account_id, a.display_name AS account_name, a.is_archived AS account_archived,
           f.firm_id, f.display_name AS firm_name, f.is_archived AS firm_archived
    FROM accounts a
    JOIN firm f ON f.reserved_display_name = a.display_name
    WHERE a.account_type = 'GOVERNMENT'
    ORDER BY a.account_id, f.firm_id
    LIMIT ${CLASH_LIMIT}
  `.execute(db);
  return result(r.rows.map((x) => ({
    accountId: Number(x.account_id),
    accountName: x.account_name,
    accountArchived: Number(x.account_archived) === 1,
    firmId: Number(x.firm_id),
    firmName: x.firm_name,
    firmArchived: Number(x.firm_archived) === 1,
  })));
}

export interface GovernmentPlayerClash {
  accountId: number;
  accountName: string;
  accountArchived: boolean;
  accountOwnerUuid: string;
  playerUuid: string;
  playerName: string;
}

/** 3. A government account name that a real player also holds. */
export async function listGovernmentPlayerClashes(): Promise<ClashQueryResult<GovernmentPlayerClash>> {
  const r = await sql<{ account_id: number; account_name: string; account_archived: number; owner_uuid: Buffer; player_uuid: Buffer; player_name: string }>`
    SELECT a.account_id, a.display_name AS account_name, a.is_archived AS account_archived,
           a.owner_uuid_bin AS owner_uuid,
           p.player_uuid_bin AS player_uuid, p.current_name AS player_name
    FROM accounts a
    JOIN economy_players p ON p.name_lower = a.display_name
    WHERE a.account_type = 'GOVERNMENT'
      AND p.current_name <> HEX(p.player_uuid_bin)
    ORDER BY a.account_id, p.player_uuid_bin
    LIMIT ${CLASH_LIMIT}
  `.execute(db);
  return result(r.rows.map((x) => ({
    accountId: Number(x.account_id),
    accountName: x.account_name,
    accountArchived: Number(x.account_archived) === 1,
    accountOwnerUuid: binToUuid(x.owner_uuid),
    playerUuid: binToUuid(x.player_uuid),
    playerName: x.player_name,
  })));
}

export interface GovernmentGovernmentClash {
  accountId: number;
  accountName: string;
  accountArchived: boolean;
  otherId: number;
  otherName: string;
  otherArchived: boolean;
}

/** 4. Two government accounts with the same name; each pair is listed once (lower id first). */
export async function listGovernmentGovernmentClashes(): Promise<ClashQueryResult<GovernmentGovernmentClash>> {
  const r = await sql<{ account_id: number; account_name: string; account_archived: number; other_id: number; other_name: string; other_archived: number }>`
    SELECT a.account_id, a.display_name AS account_name, a.is_archived AS account_archived,
           b.account_id AS other_id, b.display_name AS other_name, b.is_archived AS other_archived
    FROM accounts a
    JOIN accounts b ON b.account_type = 'GOVERNMENT'
                   AND b.display_name = a.display_name
                   AND b.account_id > a.account_id
    WHERE a.account_type = 'GOVERNMENT'
    ORDER BY a.account_id, b.account_id
    LIMIT ${CLASH_LIMIT}
  `.execute(db);
  return result(r.rows.map((x) => ({
    accountId: Number(x.account_id),
    accountName: x.account_name,
    accountArchived: Number(x.account_archived) === 1,
    otherId: Number(x.other_id),
    otherName: x.other_name,
    otherArchived: Number(x.other_archived) === 1,
  })));
}

// ── Facts about the clashing rows, batched by id ─────────────────────────────

export interface FirmFacts {
  firmId: number;
  createdAt: Date;
  proprietorUuid: string;
  proprietorName: string | null;
  liveAccounts: number;
  activeShops: number;
}

/**
 * Proprietor, creation date, live linked accounts and active shops for a set of
 * firms: three IN (...) queries per chunk of ids, never one per firm. Shops use
 * idx_shop_firm (shop_firm_id).
 */
export async function listFirmFacts(firmIds: readonly number[]): Promise<Map<number, FirmFacts>> {
  const out = new Map<number, FirmFacts>();
  for (const ids of chunks([...new Set(firmIds)])) {
    const list = sql.join(ids);
    const [firms, accounts, shops] = await Promise.all([
      sql<{ firm_id: number; created_at: Date; proprietor_uuid: Buffer; proprietor_name: string | null }>`
        SELECT f.firm_id, f.created_at, f.proprietor_uuid_bin AS proprietor_uuid, p.current_name AS proprietor_name
        FROM firm f
        LEFT JOIN economy_players p ON p.player_uuid_bin = f.proprietor_uuid_bin
        WHERE f.firm_id IN (${list})
      `.execute(db),
      sql<{ firm_id: number; n: number }>`
        SELECT firm_id, COUNT(*) AS n FROM firm_accounts
        WHERE firm_id IN (${list}) AND removed_at IS NULL
        GROUP BY firm_id
      `.execute(db),
      sql<{ firm_id: number; n: number }>`
        SELECT shop_firm_id AS firm_id, COUNT(*) AS n FROM chestshop_shop
        WHERE shop_firm_id IN (${list}) AND active = 1
        GROUP BY shop_firm_id
      `.execute(db),
    ]);
    const accountCounts = new Map(accounts.rows.map((x) => [Number(x.firm_id), Number(x.n)]));
    const shopCounts = new Map(shops.rows.map((x) => [Number(x.firm_id), Number(x.n)]));
    for (const x of firms.rows) {
      const firmId = Number(x.firm_id);
      out.set(firmId, {
        firmId,
        createdAt: x.created_at,
        proprietorUuid: binToUuid(x.proprietor_uuid),
        proprietorName: x.proprietor_name,
        liveAccounts: accountCounts.get(firmId) ?? 0,
        activeShops: shopCounts.get(firmId) ?? 0,
      });
    }
  }
  return out;
}

/**
 * Which of these player UUIDs already redirect to which government account:
 * keys of `<account id>:<player uuid>`. account_redirects is keyed by the
 * redirected UUID, so this is a primary-key lookup.
 */
export async function listAccountRedirects(playerUuids: readonly string[]): Promise<Set<string>> {
  const out = new Set<string>();
  for (const uuids of chunks([...new Set(playerUuids)])) {
    const r = await sql<{ account_id: number; redirect_uuid: Buffer }>`
      SELECT account_id, redirect_uuid_bin AS redirect_uuid FROM account_redirects
      WHERE redirect_uuid_bin IN (${sql.join(uuids.map(uuidToBin))})
    `.execute(db);
    for (const x of r.rows) out.add(`${Number(x.account_id)}:${binToUuid(x.redirect_uuid)}`);
  }
  return out;
}

/**
 * The candidates that a player, a reserved firm name or a government account
 * already holds, returned exactly as given. The database compares them, with
 * the same collation and the same namespace rules as the clash queries, so
 * "tilly-firm" and "Tilly-Firm" are one name here as they are in storage.
 */
export async function findTakenNames(candidates: readonly string[]): Promise<Set<string>> {
  const out = new Set<string>();
  for (const names of chunks([...new Set(candidates)], 200)) {
    const derived = sql.join(names.map((n, i) => (i === 0 ? sql`SELECT ${n} AS cand` : sql`SELECT ${n}`)), sql` UNION ALL `);
    const r = await sql<{ cand: string }>`
      SELECT c.cand FROM (${derived}) c
      WHERE EXISTS (SELECT 1 FROM economy_players p WHERE p.name_lower = c.cand AND p.current_name <> HEX(p.player_uuid_bin))
         OR EXISTS (SELECT 1 FROM firm f WHERE f.reserved_display_name = c.cand)
         OR EXISTS (SELECT 1 FROM accounts a WHERE a.account_type = 'GOVERNMENT' AND a.display_name = c.cand)
    `.execute(db);
    for (const x of r.rows) out.add(x.cand);
  }
  return out;
}

/**
 * Who holds each of these names, keyed by the candidate exactly as given (a name
 * nobody holds has no entry). The same lookup as {@link findTakenNames}, same
 * collation, same namespace rules and the same index-friendly shape, but it
 * names the holders: one query per kind per chunk, each driven from the
 * candidates and joined on a plain column.
 */
export async function findNameHolders(candidates: readonly string[]): Promise<Map<string, NameHolder[]>> {
  const out = new Map<string, NameHolder[]>();
  const add = (cand: string, holder: NameHolder) => {
    const list = out.get(cand);
    if (list) list.push(holder);
    else out.set(cand, [holder]);
  };
  for (const names of chunks([...new Set(candidates)], 200)) {
    const derived = sql.join(names.map((n, i) => (i === 0 ? sql`SELECT ${n} AS cand` : sql`SELECT ${n}`)), sql` UNION ALL `);
    const [players, firms, accounts] = await Promise.all([
      sql<{ cand: string; player_uuid: Buffer; player_name: string }>`
        SELECT c.cand, p.player_uuid_bin AS player_uuid, p.current_name AS player_name
        FROM (${derived}) c
        JOIN economy_players p ON p.name_lower = c.cand
        WHERE p.current_name <> HEX(p.player_uuid_bin)
      `.execute(db),
      sql<{ cand: string; firm_id: number }>`
        SELECT c.cand, f.firm_id
        FROM (${derived}) c
        JOIN firm f ON f.reserved_display_name = c.cand
      `.execute(db),
      sql<{ cand: string; account_id: number }>`
        SELECT c.cand, a.account_id
        FROM (${derived}) c
        JOIN accounts a ON a.account_type = 'GOVERNMENT' AND a.display_name = c.cand
      `.execute(db),
    ]);
    for (const x of players.rows) add(x.cand, { kind: 'player', uuid: binToUuid(x.player_uuid), name: x.player_name });
    for (const x of firms.rows) add(x.cand, { kind: 'firm', id: Number(x.firm_id) });
    for (const x of accounts.rows) add(x.cand, { kind: 'government', id: Number(x.account_id) });
  }
  return out;
}
