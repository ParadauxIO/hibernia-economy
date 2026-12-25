import { isValidFirmName, type NameClash } from '@/lib/names/clashes';

// The pure half of fixing name clashes from the names page (PAR-501): turn the
// current clash report plus a selection into a plan, one entry per distinct
// firm. A firm can appear in two rows (firm and player, government and firm);
// it is planned once. Nothing here touches the database or the REST API.

/** The two fixes the page can apply, named by the clash action they carry out. */
export const FIX_ACTIONS = ['rename-firm', 'release-name'] as const;
export type FixAction = (typeof FIX_ACTIONS)[number];

/** The most firms one bulk request may touch. */
export const MAX_BULK_FIRMS = 200;

/** One firm the caller wants fixed. `newName` is the staff-typed name for a rename, if any. */
export interface FixRequest {
  firmId: number;
  action: FixAction;
  newName?: string | null | undefined;
}

/**
 * What the browser asks to fix: one row (with the staff-typed new name for a
 * rename), or every row matching the table's current search and filters for one
 * action. For bulk the server derives the rows itself from `query` (the table's
 * q, f and sort); it never takes names or firm ids from the browser.
 */
export type FixSelection =
  | { kind: 'row'; key: string; newName?: string | null | undefined }
  | { kind: 'bulk'; action: FixAction; query: string };

/** Who holds a name in the shared namespace. */
export type NameHolder =
  | { kind: 'player'; uuid: string; name: string }
  | { kind: 'firm'; id: number }
  | { kind: 'government'; id: number };

/** "a player (Tilly)", "firm #12", "government account #5". */
export function describeHolder(holder: NameHolder): string {
  switch (holder.kind) {
    case 'player': return `a player (${holder.name})`;
    case 'firm': return `firm #${holder.id}`;
    case 'government': return `government account #${holder.id}`;
  }
}

export type SkipReason =
  | 'no-suggestion'
  | 'no-longer-clashes'
  | 'state-changed'
  | 'live-accounts'
  | 'invalid-name'
  | 'name-taken'
  | 'duplicate-name';

/** A firm that will be changed. `newName` is set for a rename. */
export interface PlannedFix {
  firmId: number;
  firmName: string;
  action: FixAction;
  newName: string | null;
}

/** A firm that will not be changed, with a reason staff can act on. */
export interface SkippedFix {
  firmId: number;
  firmName: string | null;
  action: FixAction;
  reason: SkipReason;
  message: string;
}

export interface FixPlan {
  fixes: PlannedFix[];
  skipped: SkippedFix[];
}

/** The name a rename request would use: the staff-typed one, else the report's suggestion. */
function requestedName(request: FixRequest, rows: readonly NameClash[]): string | null {
  const typed = request.newName?.trim();
  if (typed) return typed;
  return rows.find((r) => r.suggestedName)?.suggestedName ?? null;
}

function rowsOf(clashes: readonly NameClash[], firmId: number): NameClash[] {
  return clashes.filter((c) => c.firm?.id === firmId);
}

/** Every new name the plan will need to know the holders of, so the caller can look them up in one query. */
export function namesToCheck(clashes: readonly NameClash[], requests: readonly FixRequest[]): string[] {
  const names = new Set<string>();
  for (const request of requests) {
    if (request.action !== 'rename-firm') continue;
    const name = requestedName(request, rowsOf(clashes, request.firmId));
    if (name) names.add(name);
  }
  return [...names];
}

/**
 * The plan for these requests against the current clash report.
 *
 * `holders` says who holds each candidate name (a missing entry means nobody);
 * the firm being renamed never counts as its own holder. Requests for the same
 * firm after the first are ignored. A skip is never an error: the rest of the
 * plan stands.
 */
export function planNameFixes(
  clashes: readonly NameClash[],
  requests: readonly FixRequest[],
  holders: ReadonlyMap<string, readonly NameHolder[]>,
): FixPlan {
  const plan: FixPlan = { fixes: [], skipped: [] };
  const seenFirms = new Set<number>();
  const claimedNames = new Set<string>();

  for (const request of requests) {
    if (seenFirms.has(request.firmId)) continue;
    seenFirms.add(request.firmId);

    const rows = rowsOf(clashes, request.firmId);
    const firm = rows[0]?.firm ?? null;
    const skip = (reason: SkipReason, message: string) =>
      plan.skipped.push({ firmId: request.firmId, firmName: firm?.name ?? null, action: request.action, reason, message });

    if (!firm) {
      skip('no-longer-clashes', 'This firm no longer shares its name with a player or a government account.');
      continue;
    }
    // The clash action follows the firm's state, so a mismatch means it was disbanded (or not) since the request was made.
    if (!rows.some((r) => r.action === request.action)) {
      skip(
        'state-changed',
        request.action === 'rename-firm'
          ? 'This firm has been disbanded since. Release its name instead.'
          : 'This firm is active. Rename it instead; only a disbanded firm can have its name released.',
      );
      continue;
    }

    if (request.action === 'release-name') {
      if (firm.liveAccounts > 0) {
        skip(
          'live-accounts',
          `This disbanded firm still has ${firm.liveAccounts} live ${firm.liveAccounts === 1 ? 'account' : 'accounts'}, so its name cannot be released. Open the firm's page to sort out the accounts first.`,
        );
        continue;
      }
      plan.fixes.push({ firmId: firm.id, firmName: firm.name, action: 'release-name', newName: null });
      continue;
    }

    const newName = requestedName(request, rows);
    if (!newName) {
      skip('no-suggestion', 'No free name fits. Choose a new name on this firm\'s row.');
      continue;
    }
    if (!isValidFirmName(newName)) {
      skip('invalid-name', `"${newName}" is not a valid firm name. Use 2 to 32 letters, digits, spaces, underscores, full stops or hyphens, not starting with a digit.`);
      continue;
    }
    const holder = (holders.get(newName) ?? []).find((h) => !(h.kind === 'firm' && h.id === firm.id));
    if (holder) {
      skip('name-taken', `"${newName}" is already held by ${describeHolder(holder)}. Choose another name.`);
      continue;
    }
    const lower = newName.toLowerCase();
    if (claimedNames.has(lower)) {
      skip('duplicate-name', `Another firm in this change is already being renamed to "${newName}". Choose another name.`);
      continue;
    }
    claimedNames.add(lower);
    plan.fixes.push({ firmId: firm.id, firmName: firm.name, action: 'rename-firm', newName });
  }
  return plan;
}

/** The distinct firm ids of the rows, in order, for the action. */
export function firmIdsFor(rows: readonly NameClash[], action: FixAction): number[] {
  const ids: number[] = [];
  const seen = new Set<number>();
  for (const row of rows) {
    if (row.action !== action || !row.firm || seen.has(row.firm.id)) continue;
    seen.add(row.firm.id);
    ids.push(row.firm.id);
  }
  return ids;
}

/** The phrase staff type to confirm a bulk request, e.g. `RENAME 102 FIRMS` or `RELEASE 59 NAMES`. */
export function bulkConfirmationPhrase(action: FixAction, count: number): string {
  return action === 'rename-firm'
    ? `RENAME ${count} ${count === 1 ? 'FIRM' : 'FIRMS'}`
    : `RELEASE ${count} ${count === 1 ? 'NAME' : 'NAMES'}`;
}
