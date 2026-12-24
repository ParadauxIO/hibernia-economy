import 'server-only';
import { sql } from 'kysely';
import { db, binToUuid, uuidToBin } from '@/lib/db';

// account_redirects (V2): a Minecraft UUID whose Vault payments Treasury sends
// to a GOVERNMENT account instead of that UUID's personal wallet. Pure queries;
// lib/services/accountRedirects.ts decides who may run them. The explorer only
// reads this table: changes go through treasury-rest-api, its one writer.
//
// "Named" below means economy_players knows the player's real name. A player
// whose name was never learned is stored with their 32-hex UUID as the name,
// and Treasury ignores those when it looks for name clashes
// (AccountMapper.hasGovernmentNameCollision); these queries do the same.

/** The player's own PERSONAL account. At most one per player (uq_one_personal_per_player). */
export interface RedirectWallet {
  account_id: number;
  balance: string;
  archived: boolean;
}

interface RawWallet {
  wallet_id: number | null;
  wallet_balance: string | null;
  wallet_archived: number | null;
}

function toWallet(r: RawWallet): RedirectWallet | null {
  return r.wallet_id === null ? null : { account_id: Number(r.wallet_id), balance: r.wallet_balance ?? '0.00', archived: Number(r.wallet_archived) === 1 };
}

export interface AccountRedirectRow {
  player_uuid: string;
  /** Null when the player was never seen, or only ever seen without a name. */
  player_name: string | null;
  player_last_seen: Date | null;
  account_id: number;
  account_name: string | null;
  account_type: string;
  account_archived: boolean;
  note: string | null;
  created_at: Date;
  wallet: RedirectWallet | null;
  /**
   * The player's name is also the name of an active GOVERNMENT account. Without
   * the redirect, Treasury would refuse this player's Vault payments.
   */
  name_clash: boolean;
}

/** Every redirect with what it points at. The table holds tens of rows. */
export async function listAccountRedirects(): Promise<AccountRedirectRow[]> {
  const r = await sql<RawWallet & {
    redirect_uuid_bin: Buffer; player_name: string | null; player_last_seen: Date | null;
    account_id: number; account_name: string | null; account_type: string; account_archived: number;
    note: string | null; created_at: Date; name_clash: number | string;
  }>`
    SELECT r.redirect_uuid_bin, r.account_id, r.note, r.created_at,
           CASE WHEN p.current_name <> HEX(p.player_uuid_bin) THEN p.current_name END AS player_name,
           p.last_seen AS player_last_seen,
           a.display_name AS account_name, a.account_type, a.is_archived AS account_archived,
           w.account_id AS wallet_id, COALESCE(wb.balance, 0.00) AS wallet_balance, w.is_archived AS wallet_archived,
           EXISTS (SELECT 1 FROM accounts g
                    WHERE g.account_type = 'GOVERNMENT' AND g.display_name = p.current_name AND g.is_archived = 0
                      AND p.current_name <> HEX(p.player_uuid_bin)) AS name_clash
    FROM account_redirects r
    JOIN accounts a ON a.account_id = r.account_id
    LEFT JOIN economy_players p ON p.player_uuid_bin = r.redirect_uuid_bin
    LEFT JOIN accounts w ON w.owner_uuid_bin = r.redirect_uuid_bin AND w.account_type = 'PERSONAL'
    LEFT JOIN account_balances_mat wb ON wb.account_id = w.account_id
    ORDER BY a.display_name, r.account_id, r.redirect_uuid_bin
  `.execute(db);
  return r.rows.map((row) => ({
    player_uuid: binToUuid(row.redirect_uuid_bin),
    player_name: row.player_name,
    player_last_seen: row.player_last_seen,
    account_id: Number(row.account_id),
    account_name: row.account_name,
    account_type: row.account_type,
    account_archived: Number(row.account_archived) === 1,
    note: row.note,
    created_at: row.created_at,
    wallet: toWallet(row),
    name_clash: Number(row.name_clash) === 1,
  }));
}

export interface RedirectNameClashRow {
  player_uuid: string;
  player_name: string;
  player_last_seen: Date;
  account_id: number;
  account_name: string;
  wallet: RedirectWallet | null;
}

/**
 * Named players who share their name with an active GOVERNMENT account and
 * have no redirect: the players whose Vault payments Treasury refuses.
 *
 * Treasury compares `current_name = display_name`, which ignores case.
 * `name_lower = LOWER(display_name)` matches the same rows and makes each
 * government account one probe of uq_economy_players_name instead of a scan of
 * economy_players.
 */
export async function listNameClashesWithoutRedirect(): Promise<RedirectNameClashRow[]> {
  const r = await sql<RawWallet & {
    player_uuid_bin: Buffer; player_name: string; player_last_seen: Date; account_id: number; account_name: string;
  }>`
    SELECT p.player_uuid_bin, p.current_name AS player_name, p.last_seen AS player_last_seen,
           g.account_id, g.display_name AS account_name,
           w.account_id AS wallet_id, COALESCE(wb.balance, 0.00) AS wallet_balance, w.is_archived AS wallet_archived
    FROM accounts g
    JOIN economy_players p ON p.name_lower = LOWER(g.display_name)
      AND p.current_name <> HEX(p.player_uuid_bin)
    LEFT JOIN accounts w ON w.owner_uuid_bin = p.player_uuid_bin AND w.account_type = 'PERSONAL'
    LEFT JOIN account_balances_mat wb ON wb.account_id = w.account_id
    WHERE g.account_type = 'GOVERNMENT' AND g.is_archived = 0
      AND NOT EXISTS (SELECT 1 FROM account_redirects r WHERE r.redirect_uuid_bin = p.player_uuid_bin)
    ORDER BY g.display_name, g.account_id
  `.execute(db);
  return r.rows.map((row) => ({
    player_uuid: binToUuid(row.player_uuid_bin),
    player_name: row.player_name,
    player_last_seen: row.player_last_seen,
    account_id: Number(row.account_id),
    account_name: row.account_name,
    wallet: toWallet(row),
  }));
}

export interface RedirectTargetRow {
  account_id: number;
  display_name: string | null;
}

/** Active GOVERNMENT accounts, the only accounts a redirect may point at. */
export async function listRedirectTargets(): Promise<RedirectTargetRow[]> {
  const r = await sql<RedirectTargetRow>`
    SELECT account_id, display_name
    FROM accounts
    WHERE account_type = 'GOVERNMENT' AND is_archived = 0
    ORDER BY display_name, account_id
  `.execute(db);
  return r.rows.map((row) => ({ account_id: Number(row.account_id), display_name: row.display_name }));
}

export interface StoredRedirect {
  account_id: number;
  account_name: string | null;
  note: string | null;
}

/** One player's redirect, or null when they have none. */
export async function findAccountRedirect(playerUuid: string): Promise<StoredRedirect | null> {
  const r = await sql<StoredRedirect>`
    SELECT r.account_id, a.display_name AS account_name, r.note
    FROM account_redirects r
    JOIN accounts a ON a.account_id = r.account_id
    WHERE r.redirect_uuid_bin = ${uuidToBin(playerUuid)}
  `.execute(db);
  const row = r.rows[0];
  return row ? { account_id: Number(row.account_id), account_name: row.account_name, note: row.note } : null;
}
