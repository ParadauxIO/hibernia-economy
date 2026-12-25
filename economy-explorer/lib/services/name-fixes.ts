import 'server-only';
import { applyNameClashState, type NameClash } from '@/lib/names/clashes';
import {
  MAX_BULK_FIRMS,
  firmIdsFor,
  type FixSelection,
  namesToCheck,
  planNameFixes,
  type FixAction,
  type FixPlan,
  type FixRequest,
} from '@/lib/names/fixes';
import { findNameHolders } from '@/lib/sql/names';
import { namesTable } from '@/lib/tables/names';
import { parseTableState } from '@/lib/tables/core';

// Turns what the names page asks for into firms to fix and a plan (PAR-501).
// A selection is either one row or every row matching the table filters for one
// action. Bulk is always derived here from the table state and the report this
// request just loaded: the browser never supplies names or firm ids for it.

export interface ResolvedSelection {
  action: FixAction;
  requests: FixRequest[];
  /** One row picked by hand: confirmed by retyping the firm's name. */
  single: boolean;
  /** Firms the selection covers, before the cap. */
  matching: number;
  /** More firms matched than one request may touch. */
  capped: boolean;
}

/** The firms a selection covers in this report, or why it cannot be fixed from the page. */
export function resolveSelection(clashes: readonly NameClash[], selection: FixSelection): ResolvedSelection | { error: string } {
  if (selection.kind === 'row') {
    const row = clashes.find((c) => c.key === selection.key);
    if (!row) return { error: 'That clash no longer exists. Reload the page.' };
    if ((row.action !== 'rename-firm' && row.action !== 'release-name') || !row.firm) {
      return { error: 'This kind of clash cannot be fixed from the page yet.' };
    }
    return {
      action: row.action,
      requests: [{ firmId: row.firm.id, action: row.action, newName: row.action === 'rename-firm' ? selection.newName : null }],
      single: true,
      matching: 1,
      capped: false,
    };
  }
  const state = parseTableState(new URLSearchParams(selection.query), namesTable);
  const ids = firmIdsFor(applyNameClashState(clashes, state), selection.action);
  return {
    action: selection.action,
    requests: ids.slice(0, MAX_BULK_FIRMS).map((firmId) => ({ firmId, action: selection.action })),
    single: false,
    matching: ids.length,
    capped: ids.length > MAX_BULK_FIRMS,
  };
}

/** The plan for the requests against this report, looking up who holds each new name. No permission check: callers gate. */
export async function planFixes(clashes: readonly NameClash[], requests: readonly FixRequest[]): Promise<FixPlan> {
  const names = namesToCheck(clashes, requests);
  const holders = names.length > 0 ? await findNameHolders(names) : new Map();
  return planNameFixes(clashes, requests, holders);
}
