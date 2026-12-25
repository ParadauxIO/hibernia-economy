import type { TableState } from '@/lib/tables/core';
import type { namesTable } from '@/lib/tables/names';

// The pure half of the name-clash report (PAR-501): the row model, the
// recommended action for each kind of clash, the suggested new name for a
// firm, and how a table state filters and sorts the rows. Nothing here touches
// the database, so the rules are unit tested directly.

/**
 * The firm name rules: 2 to 32 letters, digits, spaces, underscores, full stops
 * and hyphens, not starting with a digit. They live on the Java side
 * (NameValidator and validateFirmName in the Business plugin, validateName in
 * the REST API's AdminFirmService); keep this in step.
 */
export const MAX_FIRM_NAME_LENGTH = 32;
const FIRM_NAME_RULE = new RegExp(`^[A-Za-z0-9 _.-]{2,${MAX_FIRM_NAME_LENGTH}}$`);

/** Whether a rename to this name would pass the firm name rules. */
export function isValidFirmName(name: string): boolean {
  return FIRM_NAME_RULE.test(name) && !/^[0-9]/.test(name);
}

/** Appended to a firm name that clashes with a player or government account. */
export const FIRM_NAME_SUFFIX = '-Firm';

export const CLASH_KINDS = [
  { value: 'firm-player', label: 'Firm and player' },
  { value: 'government-firm', label: 'Government and firm' },
  { value: 'government-player', label: 'Government and player' },
  { value: 'government-government', label: 'Duplicate government' },
] as const;
export type ClashKind = (typeof CLASH_KINDS)[number]['value'];

export const CLASH_ACTIONS = [
  { value: 'rename-firm', label: 'Rename firm' },
  { value: 'release-name', label: 'Release name' },
  { value: 'link-identity', label: 'Link player to account' },
  { value: 'review', label: 'Staff review' },
] as const;
export type ClashAction = (typeof CLASH_ACTIONS)[number]['value'];

export interface ClashFirm {
  id: number;
  name: string;
  archived: boolean;
  createdAt: Date | null;
  proprietorUuid: string | null;
  proprietorName: string | null;
  /** Live firm_accounts links (removed_at IS NULL). */
  liveAccounts: number;
  /** Active chestshop_shop rows owned by the firm. */
  activeShops: number;
}

export interface ClashPlayer { uuid: string; name: string }

export interface ClashGovernment { id: number; name: string; archived: boolean }

/** One pair of parties that hold the same name. A name held by three parties is three rows. */
export interface NameClash {
  /** Stable per pair, so a row keeps its identity across reloads and filters. */
  key: string;
  /** The name as the firm or the first government account holds it. */
  name: string;
  kind: ClashKind;
  action: ClashAction;
  firm: ClashFirm | null;
  player: ClashPlayer | null;
  government: ClashGovernment | null;
  /** The second account of a duplicate government pair. */
  otherGovernment: ClashGovernment | null;
  /** The firm's proprietor is the clashing player. */
  sameOwner: boolean;
  /** Government and player rows: the player's UUID already redirects to the account. */
  linked: boolean | null;
  /** Government and player rows: the account's owner UUID is the player's UUID. */
  ownerIsPlayer: boolean | null;
  /** For rename-firm rows: the new name to use, or null when staff must choose one. */
  suggestedName: string | null;
}

/**
 * What staff should do about a clash.
 *  - A firm (active or disbanded) that clashes with a player or government
 *    account gives way: an active firm is renamed, a disbanded firm's reserved
 *    name is released.
 *  - A government account owned by the same-named player is a pre-Treasury
 *    leftover: link the player to the account and retire the player.
 *  - Anything else involving a government account needs a person to decide.
 */
export function recommendAction(input: { kind: ClashKind; firmArchived: boolean; ownerIsPlayer: boolean }): ClashAction {
  switch (input.kind) {
    case 'firm-player':
    case 'government-firm':
      return input.firmArchived ? 'release-name' : 'rename-firm';
    case 'government-player':
      return input.ownerIsPlayer ? 'link-identity' : 'review';
    case 'government-government':
      return 'review';
  }
}

/** The names to try, in order: `<name>-Firm`, then `<name>-Firm-<firm id>`. */
export function suggestionCandidates(firmName: string, firmId: number): [string, string] {
  return [`${firmName}${FIRM_NAME_SUFFIX}`, `${firmName}${FIRM_NAME_SUFFIX}-${firmId}`];
}

/**
 * The new name for a firm being renamed. The first candidate that passes the
 * firm name rules and is not taken wins; null means staff must choose one.
 * `isTaken` says whether a player, a reserved firm name or a government
 * account holds the name.
 */
export function suggestFirmName(firmName: string, firmId: number, isTaken: (name: string) => boolean): string | null {
  for (const candidate of suggestionCandidates(firmName, firmId)) {
    if (isValidFirmName(candidate) && !isTaken(candidate)) return candidate;
  }
  return null;
}

type NamesState = TableState<typeof namesTable>;

const kindRank = new Map<string, number>(CLASH_KINDS.map((k, i) => [k.value, i]));
const actionRank = new Map<string, number>(CLASH_ACTIONS.map((a, i) => [a.value, i]));

/** Whether a row passes one filter chip. Values within a chip are alternatives. */
function matches(row: NameClash, field: string, values: readonly string[]): boolean {
  switch (field) {
    case 'kind': return values.includes(row.kind);
    case 'action': return values.includes(row.action);
    case 'firm':
      return row.firm !== null && values.includes(row.firm.archived ? 'disbanded' : 'active');
    case 'owner':
      // "Different owner" only means something for a firm and a player.
      return values.some((v) => (v === 'same' ? row.sameOwner : v === 'different' ? row.kind === 'firm-player' && !row.sameOwner : false));
    default: return true;
  }
}

/**
 * The state's search, filter chips and sort applied to the whole list. Rows tie
 * on the sort field fall back to name, kind and key, so paging is stable. Does
 * not page: callers slice.
 */
export function applyNameClashState(rows: readonly NameClash[], state: Pick<NamesState, 'q' | 'filters' | 'sort'>): NameClash[] {
  const q = state.q.trim().toLowerCase();
  const out = rows.filter((row) => {
    if (q && !row.name.toLowerCase().includes(q)) return false;
    return state.filters.every((f) => matches(row, f.field, f.values));
  });
  const byName = (a: NameClash, b: NameClash) => compare(a.name.toLowerCase(), b.name.toLowerCase());
  const primary = (a: NameClash, b: NameClash): number => {
    switch (state.sort.field) {
      case 'kind': return (kindRank.get(a.kind) ?? 0) - (kindRank.get(b.kind) ?? 0);
      case 'action': return (actionRank.get(a.action) ?? 0) - (actionRank.get(b.action) ?? 0);
      default: return byName(a, b);
    }
  };
  const sign = state.sort.dir === 'desc' ? -1 : 1;
  return out.sort((a, b) => sign * primary(a, b) || byName(a, b) || (kindRank.get(a.kind) ?? 0) - (kindRank.get(b.kind) ?? 0) || compare(a.key, b.key));
}

function compare(a: string, b: string): number {
  return a < b ? -1 : a > b ? 1 : 0;
}

/** How many rows recommend each action. */
export function countByAction(rows: readonly NameClash[]): Record<ClashAction, number> {
  const counts: Record<ClashAction, number> = { 'rename-firm': 0, 'release-name': 0, 'link-identity': 0, review: 0 };
  for (const r of rows) counts[r.action] += 1;
  return counts;
}
