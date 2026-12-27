import 'server-only';
import { requirePermission } from '@/lib/auth/access';
import type { Viewer } from '@/lib/auth/viewer';
import { auditView } from '@/lib/audit';
import { memo } from '@/lib/cache';
import {
  countWrapped, findWrapped, listWrapped, listWrappedEditions, summariseWrapped,
  type WrappedEdition, type WrappedListItem, type WrappedQuery, type WrappedRecapRow, type WrappedSummary,
} from '@/lib/sql/wrapped';
import { parseRecap, prettyJson, type Recap } from '@/lib/wrapped';

export type { WrappedListItem } from '@/lib/sql/wrapped';

// /admin/wrapped: staff read the recaps stored for /treasury wrapped (PAR-654,
// treasury_wrapped). Read only, and gated by wrapped.read alone: that is an
// RBAC permission on the page, separate from the account and firm membership
// that decides what a player sees of their own recap. A recap holds one
// player's yearly income and spending, so each page view is audited.
//
// The summary parses every recap of the edition, so it is computed once per
// five minutes and shared; the list and the recap read one page or one row.

const SUMMARY_WINDOW_MS = 5 * 60_000;

export interface WrappedIndex {
  editions: WrappedEdition[];
  edition: number | null;
  summary: WrappedSummary | null;
  total: number;
  rows: WrappedListItem[];
}

/** The editions, and for the chosen one (default: newest) its summary and one page of recaps. */
export async function getWrappedIndex(viewer: Viewer, query: Omit<WrappedQuery, 'edition'> & { edition: number | null }): Promise<WrappedIndex> {
  requirePermission(viewer, 'wrapped.read');
  await auditView(viewer, { path: '/admin/wrapped', targetType: 'global' });
  const editions = await listWrappedEditions();
  const edition = query.edition !== null && editions.some((e) => e.edition === query.edition) ? query.edition : editions[0]?.edition ?? null;
  if (edition === null) return { editions, edition, summary: null, total: 0, rows: [] };
  const [summary, total, rows] = await Promise.all([
    memo(`wrapped-summary:v1:${edition}`, SUMMARY_WINDOW_MS, () => summariseWrapped(edition)),
    countWrapped({ edition, q: query.q }),
    listWrapped({ ...query, edition }),
  ]);
  return { editions, edition, summary, total, rows };
}

export interface WrappedDetail {
  row: WrappedRecapRow;
  /** Null when the stored recap is not one this page can draw. */
  recap: Recap | null;
  rawFacts: string | null;
  rawCaptions: string | null;
}

/** One player's stored recap, or null when the edition has none for them. */
export async function getWrappedDetail(viewer: Viewer, uuid: string, edition: number): Promise<WrappedDetail | null> {
  requirePermission(viewer, 'wrapped.read');
  await auditView(viewer, { path: '/admin/wrapped', targetType: 'player', targetId: uuid });
  const row = await findWrapped(uuid, edition);
  if (!row) return null;
  return { row, recap: parseRecap(row.recap), rawFacts: prettyJson(row.facts), rawCaptions: prettyJson(row.captions) };
}
