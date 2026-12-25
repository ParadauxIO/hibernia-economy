import 'server-only';
import { requirePermission } from '@/lib/auth/access';
import type { Viewer } from '@/lib/auth/viewer';
import {
  applyNameClashState,
  countByAction,
  recommendAction,
  suggestFirmName,
  suggestionCandidates,
  type ClashAction,
  type ClashFirm,
  type ClashKind,
  type NameClash,
} from '@/lib/names/clashes';
import {
  CLASH_LIMIT,
  findTakenNames,
  listAccountRedirects,
  listFirmFacts,
  listFirmPlayerClashes,
  listGovernmentFirmClashes,
  listGovernmentGovernmentClashes,
  listGovernmentPlayerClashes,
  type FirmFacts,
} from '@/lib/sql/names';
import { firmIdsFor } from '@/lib/names/fixes';
import type { NamesState } from '@/lib/tables/names';

// The admin name-clash report (PAR-501). Loads every clash (a few hundred rows
// in production, each query capped at CLASH_LIMIT), works out the recommended
// action and a suggested new name for each, and filters, sorts and pages in
// memory. Read-only: fixes go through lib/actions/admin-names.ts.

/** The report needs both: firms to see the firm side, accounts to see the government side. */
function requireNamesAccess(viewer: Viewer): asserts viewer is Extract<Viewer, { anon: false }> {
  requirePermission(viewer, 'firm.admin.read');
  requirePermission(viewer, 'account.admin.read');
}

export interface NameClashReport {
  clashes: NameClash[];
  /** Kinds whose query hit CLASH_LIMIT, so the list may be incomplete. */
  truncated: ClashKind[];
  limit: number;
}

function firmOf(id: number, name: string, archived: boolean, facts: FirmFacts | undefined): ClashFirm {
  return {
    id,
    name,
    archived,
    createdAt: facts?.createdAt ?? null,
    proprietorUuid: facts?.proprietorUuid ?? null,
    proprietorName: facts?.proprietorName ?? null,
    liveAccounts: facts?.liveAccounts ?? 0,
    activeShops: facts?.activeShops ?? 0,
  };
}

/** Every name clash, with the recommended action and suggested name. No permission check: callers gate. */
export async function loadNameClashes(): Promise<NameClashReport> {
  const [firmPlayer, govFirm, govPlayer, govGov] = await Promise.all([
    listFirmPlayerClashes(),
    listGovernmentFirmClashes(),
    listGovernmentPlayerClashes(),
    listGovernmentGovernmentClashes(),
  ]);

  const firmIds = [...firmPlayer.rows.map((r) => r.firmId), ...govFirm.rows.map((r) => r.firmId)];
  const [facts, redirects] = await Promise.all([
    listFirmFacts(firmIds),
    listAccountRedirects(govPlayer.rows.map((r) => r.playerUuid)),
  ]);

  const clashes: NameClash[] = [];

  for (const r of firmPlayer.rows) {
    const firm = firmOf(r.firmId, r.firmName, r.firmArchived, facts.get(r.firmId));
    clashes.push({
      key: `firm-player:${r.firmId}:${r.playerUuid}`,
      name: r.firmName,
      kind: 'firm-player',
      action: recommendAction({ kind: 'firm-player', firmArchived: r.firmArchived, ownerIsPlayer: false }),
      firm,
      player: { uuid: r.playerUuid, name: r.playerName },
      government: null,
      otherGovernment: null,
      sameOwner: firm.proprietorUuid === r.playerUuid,
      linked: null,
      ownerIsPlayer: null,
      suggestedName: null,
    });
  }

  for (const r of govFirm.rows) {
    clashes.push({
      key: `government-firm:${r.accountId}:${r.firmId}`,
      name: r.accountName,
      kind: 'government-firm',
      action: recommendAction({ kind: 'government-firm', firmArchived: r.firmArchived, ownerIsPlayer: false }),
      firm: firmOf(r.firmId, r.firmName, r.firmArchived, facts.get(r.firmId)),
      player: null,
      government: { id: r.accountId, name: r.accountName, archived: r.accountArchived },
      otherGovernment: null,
      sameOwner: false,
      linked: null,
      ownerIsPlayer: null,
      suggestedName: null,
    });
  }

  for (const r of govPlayer.rows) {
    const ownerIsPlayer = r.accountOwnerUuid === r.playerUuid;
    clashes.push({
      key: `government-player:${r.accountId}:${r.playerUuid}`,
      name: r.accountName,
      kind: 'government-player',
      action: recommendAction({ kind: 'government-player', firmArchived: false, ownerIsPlayer }),
      firm: null,
      player: { uuid: r.playerUuid, name: r.playerName },
      government: { id: r.accountId, name: r.accountName, archived: r.accountArchived },
      otherGovernment: null,
      sameOwner: false,
      linked: redirects.has(`${r.accountId}:${r.playerUuid}`),
      ownerIsPlayer,
      suggestedName: null,
    });
  }

  for (const r of govGov.rows) {
    clashes.push({
      key: `government-government:${r.accountId}:${r.otherId}`,
      name: r.accountName,
      kind: 'government-government',
      action: recommendAction({ kind: 'government-government', firmArchived: false, ownerIsPlayer: false }),
      firm: null,
      player: null,
      government: { id: r.accountId, name: r.accountName, archived: r.accountArchived },
      otherGovernment: { id: r.otherId, name: r.otherName, archived: r.otherArchived },
      sameOwner: false,
      linked: null,
      ownerIsPlayer: null,
      suggestedName: null,
    });
  }

  // One lookup for every candidate name of every firm that has to be renamed.
  const renames = clashes.filter((c) => c.action === 'rename-firm' && c.firm);
  const taken = await findTakenNames(renames.flatMap((c) => suggestionCandidates(c.firm!.name, c.firm!.id)));
  for (const c of renames) c.suggestedName = suggestFirmName(c.firm!.name, c.firm!.id, (n) => taken.has(n));

  const truncated: ClashKind[] = [];
  if (firmPlayer.truncated) truncated.push('firm-player');
  if (govFirm.truncated) truncated.push('government-firm');
  if (govPlayer.truncated) truncated.push('government-player');
  if (govGov.truncated) truncated.push('government-government');
  return { clashes, truncated, limit: CLASH_LIMIT };
}

export interface NameClashPage {
  rows: NameClash[];
  /** Rows matching the state, before paging. */
  total: number;
  page: number;
  /** All clashes, whatever the filters. */
  all: number;
  /** Distinct firms the page could fix (rename or release) among the rows matching the state, whatever the page. */
  fixable: { 'rename-firm': number; 'release-name': number };
  /** Clashes per recommended action, whatever the filters. */
  counts: Record<ClashAction, number>;
  truncated: ClashKind[];
  limit: number;
}

/** The clash list for /admin/names: one page of the filtered, sorted rows plus the unfiltered summary. */
export async function getNameClashes(viewer: Viewer, state: NamesState): Promise<NameClashPage> {
  requireNamesAccess(viewer);
  const report = await loadNameClashes();
  const matching = applyNameClashState(report.clashes, state);
  const page = Math.min(state.page, Math.max(1, Math.ceil(matching.length / state.limit)));
  return {
    rows: matching.slice((page - 1) * state.limit, page * state.limit),
    total: matching.length,
    page,
    all: report.clashes.length,
    fixable: { 'rename-firm': firmIdsFor(matching, 'rename-firm').length, 'release-name': firmIdsFor(matching, 'release-name').length },
    counts: countByAction(report.clashes),
    truncated: report.truncated,
    limit: report.limit,
  };
}

/** A batch of the filtered, sorted rows for the CSV export. */
export async function listNameClashesForExport(viewer: Viewer, state: NamesState, offset: number, limit: number): Promise<{ rows: NameClash[]; next: number | null }> {
  requireNamesAccess(viewer);
  const matching = applyNameClashState((await loadNameClashes()).clashes, state);
  return { rows: matching.slice(offset, offset + limit), next: offset + limit < matching.length ? offset + limit : null };
}
