import 'server-only';
import { z } from 'zod';
import { getViewer, type Viewer } from '@/lib/auth/viewer';
import { hasPermission } from '@/lib/auth/policy';
import { requirePermission } from '@/lib/auth/access';
import { auditMutation, auditView } from '@/lib/audit';
import { fmtAmtFull } from '@/lib/format';
import {
  findAccountRedirect, listAccountRedirects, listNameClashesWithoutRedirect, listRedirectTargets,
  type AccountRedirectRow, type RedirectNameClashRow, type RedirectTargetRow, type RedirectWallet,
} from '@/lib/sql/accountRedirects';
import { findAccount } from '@/lib/sql/ledger';
import { findPlayerByName, findPlayerByUuid, listOwnedAccounts } from '@/lib/sql/players';
import { deleteAccountRedirect, setAccountRedirect, type AccountRedirectValue } from '@/lib/treasury';

// /admin/account-redirects: which GOVERNMENT account a Minecraft account's Vault
// payments use instead of its personal wallet (account_redirects, V2).
//
// A redirect lets whoever controls that Minecraft account spend the government
// account through any Vault plugin, so account_redirects.manage is as powerful
// as account.transfer. The explorer reads the table and asks treasury-rest-api
// to change it (wiki/architecture.md); every change is audited with the redirect
// before and after.

type SignedIn = Extract<Viewer, { anon: false }>;

const PAGE = '/admin/account-redirects';
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const BARE_UUID_RE = /^[0-9a-f]{32}$/i;
const NIL_UUID = '00000000-0000-0000-0000-000000000000';
const MAX_ACCOUNT_ID = 4294967295; // accounts.account_id INT UNSIGNED
const MAX_NOTE_LENGTH = 255; // account_redirects.note VARCHAR(255)
const MAX_PLAYER_TEXT = 64; // what the form accepts: a name or UUID with room for stray spaces

/** A wallet as a viewer may see it: its balance needs account.read.all. */
export type VisibleWallet = Omit<RedirectWallet, 'balance'> & { balance: string | null };

export interface AccountRedirectsAdmin {
  redirects: (Omit<AccountRedirectRow, 'wallet'> & { wallet: VisibleWallet | null })[];
  /** Named players who share a name with an active government account and have no redirect. */
  clashes: (Omit<RedirectNameClashRow, 'wallet'> & { wallet: VisibleWallet | null })[];
  /** The active government accounts a redirect may point at. */
  targets: RedirectTargetRow[];
}

/**
 * The tool lists personal wallets of other players. Their balances are private
 * account data, so they are shown only to viewers who may read any account.
 */
function visibleWallet(viewer: Viewer, wallet: RedirectWallet | null): VisibleWallet | null {
  return wallet && { ...wallet, balance: hasPermission(viewer, 'account.read.all') ? wallet.balance : null };
}

export async function getAccountRedirectsAdmin(): Promise<AccountRedirectsAdmin> {
  const viewer = await getViewer();
  requirePermission(viewer, 'account_redirects.read');
  const [redirects, clashes, targets] = await Promise.all([listAccountRedirects(), listNameClashesWithoutRedirect(), listRedirectTargets()]);
  await auditView(viewer, { path: PAGE, targetType: 'global' });
  return {
    redirects: redirects.map((r) => ({ ...r, wallet: visibleWallet(viewer, r.wallet) })),
    clashes: clashes.map((c) => ({ ...c, wallet: visibleWallet(viewer, c.wallet) })),
    targets,
  };
}

/** What an admin confirms before a redirect is created or changed. Money is already formatted. */
export interface RedirectReview {
  player: {
    uuid: string;
    /** Null when no name is on record. */
    name: string | null;
    /** False when this UUID has never been seen on this economy. */
    known: boolean;
    /** ISO time; only for players with a name on record. */
    lastSeen: string | null;
  };
  /** The redirect stored now; null when this creates one. */
  current: { accountId: number; accountName: string | null; note: string | null } | null;
  target: { accountId: number; name: string | null };
  /** The personal wallet Vault stops using. `balance` is null when the viewer may not read it. */
  wallet: { accountId: number; balance: string | null } | null;
}

const accountId = z.number().int().positive().max(MAX_ACCOUNT_ID);
const reviewInput = z.object({ player: z.string().max(MAX_PLAYER_TEXT), accountId, expectedAccountId: accountId.nullable() });
const saveInput = z.object({
  playerUuid: z.string().regex(UUID_RE),
  accountId,
  note: z.string().nullable(),
  expectedAccountId: accountId.nullable(),
});
const removeInput = z.object({ playerUuid: z.string().regex(UUID_RE), expectedAccountId: accountId });

function parse<T>(schema: z.ZodType<T>, input: unknown): T {
  const parsed = schema.safeParse(input);
  if (!parsed.success) throw new Error('Bad request.');
  return parsed.data;
}

/** A UUID as typed, with or without dashes, in canonical form; null when the text is not one. */
function asUuid(text: string): string | null {
  if (!UUID_RE.test(text) && !BARE_UUID_RE.test(text)) return null;
  return text.replaceAll('-', '').toLowerCase().replace(/^(.{8})(.{4})(.{4})(.{4})(.{12})$/, '$1-$2-$3-$4-$5');
}

/** A player whose name was never learned is stored with their 32-hex UUID as the name. */
function nameOnRecord(name: string, uuid: string): string | null {
  return name.toLowerCase() === uuid.replaceAll('-', '') ? null : name;
}

async function resolvePlayer(text: string): Promise<RedirectReview['player']> {
  const typed = text.trim();
  if (!typed) throw new Error('Enter a player name or UUID.');
  const uuid = asUuid(typed);
  if (uuid === NIL_UUID) throw new Error('Enter a player’s UUID, not the empty UUID.');
  const player = uuid ? await findPlayerByUuid(uuid) : await findPlayerByName(typed);
  if (!player) {
    if (!uuid) throw new Error(`No player named “${typed}” has been seen on this economy. Enter their UUID instead.`);
    return { uuid, name: null, known: false, lastSeen: null };
  }
  const name = nameOnRecord(player.name, player.uuid);
  return { uuid: player.uuid, name, known: true, lastSeen: name ? player.last_seen.toISOString() : null };
}

/**
 * Resolves who and what a redirect would connect, and refuses what the API
 * would refuse, so the admin confirms the real player before anything is saved.
 * `expectedAccountId` is the target the admin sees for this player (null: none).
 */
export async function reviewAccountRedirect(viewer: SignedIn, input: unknown): Promise<RedirectReview> {
  requirePermission(viewer, 'account_redirects.manage');
  const { player: text, accountId: targetId, expectedAccountId } = parse(reviewInput, input);
  const player = await resolvePlayer(text);
  const [current, target, wallets] = await Promise.all([
    findAccountRedirect(player.uuid),
    findAccount(targetId),
    listOwnedAccounts(player.uuid, 'PERSONAL', { includeArchived: true, limit: 1 }),
  ]);
  if (expectedAccountId === null && current) {
    throw new Error(`${player.name ?? 'That player'} already has a redirect to account #${current.account_id}. Change it in the table instead.`);
  }
  if (expectedAccountId !== null && current?.account_id !== expectedAccountId) {
    throw new Error('This redirect changed since you opened the page. Refresh before changing it.');
  }
  if (!target) throw new Error(`Account #${targetId} does not exist.`);
  if (target.account_type !== 'GOVERNMENT') throw new Error('A redirect can only point at a government account.');
  // Keeping an archived target only edits the note, which stays possible.
  if (target.archived === 1 && target.account_id !== current?.account_id) throw new Error('A redirect can only point at an active account.');
  const wallet = visibleWallet(viewer, wallets[0] ? { account_id: wallets[0].account_id, balance: wallets[0].balance, archived: wallets[0].archived === 1 } : null);
  return {
    player,
    current: current && { accountId: current.account_id, accountName: current.account_name, note: current.note },
    target: { accountId: target.account_id, name: target.display_name },
    wallet: wallet && { accountId: wallet.account_id, balance: wallet.balance === null ? null : fmtAmtFull(wallet.balance) },
  };
}

/** A redirect as recorded in the audit log. */
function snapshot(value: AccountRedirectValue | null) {
  return value && { accountId: value.accountId, note: value.note };
}

/**
 * Creates a redirect (`expectedAccountId` null) or changes the one that still points at `expectedAccountId`.
 * Returns the audit note when the change was made but its audit row was not written.
 */
export async function saveAccountRedirect(viewer: SignedIn, input: unknown): Promise<string | null> {
  requirePermission(viewer, 'account_redirects.manage');
  const { playerUuid, accountId: targetId, note, expectedAccountId } = parse(saveInput, input);
  const trimmed = note?.trim() || null;
  if (trimmed && trimmed.length > MAX_NOTE_LENGTH) throw new Error(`A note can be at most ${MAX_NOTE_LENGTH} characters.`);
  const uuid = playerUuid.toLowerCase();
  const change = await setAccountRedirect(uuid, { accountId: targetId, note: trimmed, expectedAccountId });
  return auditMutation(viewer, {
    action: change.previous ? 'account_redirect.update' : 'account_redirect.create',
    path: PAGE, targetType: 'account_redirect', targetId: uuid,
    before: snapshot(change.previous), after: snapshot(change.current),
  });
}

/** Removes a redirect, provided it still points at `expectedAccountId`. */
export async function removeAccountRedirect(viewer: SignedIn, input: unknown): Promise<string | null> {
  requirePermission(viewer, 'account_redirects.manage');
  const { playerUuid, expectedAccountId } = parse(removeInput, input);
  const uuid = playerUuid.toLowerCase();
  const change = await deleteAccountRedirect(uuid, expectedAccountId);
  return auditMutation(viewer, {
    action: 'account_redirect.delete', path: PAGE, targetType: 'account_redirect', targetId: uuid,
    before: snapshot(change.previous), after: null,
  });
}
