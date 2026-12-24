import { describe, expect, it, vi } from 'vitest';
import { adminToolsFor } from '@/lib/auth/admin';
import type { Permission } from '@/lib/auth/policy';
import type { Viewer } from '@/lib/auth/viewer';
import {
  MAX_FIRM_NAME_LENGTH,
  applyNameClashState,
  countByAction,
  isValidFirmName,
  recommendAction,
  suggestFirmName,
  type NameClash,
} from '@/lib/names/clashes';
import { namesTable, type NamesState } from '@/lib/tables/names';
import { parseTableState, quickFilters, isQuickActive } from '@/lib/tables/core';

const listFirmPlayerClashes = vi.hoisted(() => vi.fn());
vi.mock('@/lib/db', () => ({ db: {}, uuidToBin: () => Buffer.alloc(16), binToUuid: () => '' }));
vi.mock('@/lib/sql/names', () => ({
  CLASH_LIMIT: 1000,
  listFirmPlayerClashes,
  listGovernmentFirmClashes: vi.fn(async () => ({ rows: [], truncated: false })),
  listGovernmentPlayerClashes: vi.fn(async () => ({ rows: [], truncated: false })),
  listGovernmentGovernmentClashes: vi.fn(async () => ({ rows: [], truncated: false })),
  listFirmFacts: vi.fn(async () => new Map()),
  listAccountRedirects: vi.fn(async () => new Set()),
  findTakenNames: vi.fn(async () => new Set()),
}));
import { getNameClashes, listNameClashesForExport } from '@/lib/services/names';
import { getExport } from '@/lib/export/registry';
import '@/lib/export/datasets/name-clashes';

const viewer = (permissions: Permission[]): Extract<Viewer, { anon: false }> => ({
  anon: false, keycloakSub: 's', minecraftUuid: null, minecraftName: null, linked: false, role: 'x', capabilities: [], permissions,
});
const state = (qs = '') => parseTableState(new URLSearchParams(qs), namesTable);

describe('recommended action', () => {
  it('renames an active firm and releases a disbanded one, for both player and government clashes', () => {
    for (const kind of ['firm-player', 'government-firm'] as const) {
      expect(recommendAction({ kind, firmArchived: false, ownerIsPlayer: false })).toBe('rename-firm');
      expect(recommendAction({ kind, firmArchived: true, ownerIsPlayer: false })).toBe('release-name');
    }
  });

  it('links a government account to its same-named owner and sends other players to review', () => {
    expect(recommendAction({ kind: 'government-player', firmArchived: false, ownerIsPlayer: true })).toBe('link-identity');
    expect(recommendAction({ kind: 'government-player', firmArchived: false, ownerIsPlayer: false })).toBe('review');
  });

  it('sends duplicate government names to review', () => {
    expect(recommendAction({ kind: 'government-government', firmArchived: false, ownerIsPlayer: true })).toBe('review');
  });
});

describe('suggested firm name', () => {
  const free = () => false;

  it('adds -Firm when that name is free', () => {
    expect(suggestFirmName('Tilly', 7, free)).toBe('Tilly-Firm');
  });

  it('falls back to -Firm-<id> when -Firm is taken', () => {
    expect(suggestFirmName('Tilly', 7, (n) => n === 'Tilly-Firm')).toBe('Tilly-Firm-7');
  });

  it('gives no name when both candidates are taken', () => {
    expect(suggestFirmName('Tilly', 7, (n) => n.startsWith('Tilly-Firm'))).toBeNull();
  });

  it('skips a candidate that is over the name limit, and gives none when both are', () => {
    expect(MAX_FIRM_NAME_LENGTH).toBe(32);
    const fits = 'a'.repeat(MAX_FIRM_NAME_LENGTH - '-Firm'.length);
    expect(suggestFirmName(fits, 7, free)).toBe(`${fits}-Firm`);
    // "-Firm" would be 33 characters and "-Firm-7" longer still.
    expect(suggestFirmName(`${fits}b`, 7, free)).toBeNull();
    // Exactly 32 with "-Firm-7" when the name is 25 characters: "-Firm" fits, so it wins.
    expect(suggestFirmName('a'.repeat(25), 7, free)).toBe(`${'a'.repeat(25)}-Firm`);
    // -Firm taken and -Firm-7 over the limit.
    const long = 'a'.repeat(MAX_FIRM_NAME_LENGTH - '-Firm'.length);
    expect(suggestFirmName(long, 7, (n) => n === `${long}-Firm`)).toBeNull();
  });

  it('gives no name when the rename would break the firm name rules', () => {
    // An older firm whose name has a character the rules no longer allow, or starts with a digit.
    expect(suggestFirmName("Tilly's", 7, free)).toBeNull();
    expect(suggestFirmName('7Tilly', 7, free)).toBeNull();
    expect(suggestFirmName('Tilly & Co', 7, free)).toBeNull();
    expect(suggestFirmName('Tilly Co_1.2', 7, free)).toBe('Tilly Co_1.2-Firm');
  });

  it('knows the firm name rules', () => {
    expect(isValidFirmName('Ab')).toBe(true);
    expect(isValidFirmName('A')).toBe(false);
    expect(isValidFirmName('a'.repeat(32))).toBe(true);
    expect(isValidFirmName('a'.repeat(33))).toBe(false);
    expect(isValidFirmName('Acme-Firm 2_b.c')).toBe(true);
    expect(isValidFirmName('2Acme')).toBe(false);
    expect(isValidFirmName('Acme<b>')).toBe(false);
    expect(isValidFirmName('Acme\n')).toBe(false);
  });
});

function clash(over: Partial<NameClash> & Pick<NameClash, 'key' | 'name'>): NameClash {
  return {
    kind: 'firm-player', action: 'rename-firm', firm: null, player: null, government: null, otherGovernment: null,
    sameOwner: false, linked: null, ownerIsPlayer: null, suggestedName: null, ...over,
  };
}
const firm = (archived: boolean) => ({ id: 1, name: 'x', archived, createdAt: null, proprietorUuid: null, proprietorName: null, liveAccounts: 0, activeShops: 0 });

const rows: NameClash[] = [
  clash({ key: 'a', name: 'zeta', kind: 'firm-player', action: 'rename-firm', firm: firm(false), sameOwner: true }),
  clash({ key: 'b', name: 'Alpha', kind: 'firm-player', action: 'release-name', firm: firm(true) }),
  clash({ key: 'c', name: 'beta', kind: 'government-firm', action: 'rename-firm', firm: firm(false) }),
  clash({ key: 'd', name: 'Gamma', kind: 'government-player', action: 'link-identity' }),
  clash({ key: 'e', name: 'gamma', kind: 'government-government', action: 'review' }),
  clash({ key: 'f', name: 'delta', kind: 'firm-player', action: 'rename-firm', firm: firm(false) }),
];
const keys = (qs: string, list = rows) => applyNameClashState(list, state(qs)).map((r) => r.key);

describe('filtering and sorting the clash list', () => {
  it('sorts by name, ignoring case, by default; ties fall back to the key', () => {
    expect(keys('')).toEqual(['b', 'c', 'f', 'd', 'e', 'a']);
  });

  it('reverses the primary sort only', () => {
    expect(keys('sort=name&dir=desc')).toEqual(['a', 'd', 'e', 'f', 'c', 'b']);
  });

  it('sorts by clash kind and by action in their declared order', () => {
    expect(keys('sort=kind')).toEqual(['b', 'f', 'a', 'c', 'd', 'e']);
    expect(keys('sort=action')).toEqual(['c', 'f', 'a', 'b', 'd', 'e']);
  });

  it('filters by clash, action, firm state and same owner', () => {
    expect(keys('f=kind:in:government-firm,government-player')).toEqual(['c', 'd']);
    expect(keys('f=action:in:rename-firm')).toEqual(['c', 'f', 'a']);
    expect(keys('f=firm:in:disbanded')).toEqual(['b']);
    expect(keys('f=firm:in:active')).toEqual(['c', 'f', 'a']);
    expect(keys('f=owner:in:same')).toEqual(['a']);
    // "Different owner" only applies to a firm and a player.
    expect(keys('f=owner:in:different')).toEqual(['b', 'f']);
  });

  it('combines filters with AND and searches the name case-insensitively', () => {
    expect(keys('f=action:in:rename-firm&f=kind:in:firm-player')).toEqual(['f', 'a']);
    expect(keys('q=GAM')).toEqual(['d', 'e']);
    expect(keys('q=gam&f=kind:in:government-player')).toEqual(['d']);
    expect(keys('q=nothing-like-this')).toEqual([]);
  });

  it('does not change the list it is given', () => {
    const before = rows.map((r) => r.key);
    applyNameClashState(rows, state('sort=kind&dir=desc'));
    expect(rows.map((r) => r.key)).toEqual(before);
  });

  it('defines the three quick filters the page promises', () => {
    const quick = quickFilters(namesTable);
    expect(quick.map((q) => q.label)).toEqual(['To rename', 'To release', 'Government']);
    const byLabel = (label: string) => quick.find((q) => q.label === label)!;
    expect(keys('f=action:in:release-name')).toEqual(['b']);
    expect(isQuickActive(state('f=action:in:release-name'), byLabel('To release'))).toBe(true);
    expect(isQuickActive(state('f=action:in:rename-firm'), byLabel('To release'))).toBe(false);
    expect(applyNameClashState(rows, { ...state(), filters: byLabel('Government').filters as NamesState['filters'] }).map((r) => r.key)).toEqual(['c', 'd', 'e']);
  });

  it('counts clashes per action', () => {
    expect(countByAction(rows)).toEqual({ 'rename-firm': 3, 'release-name': 1, 'link-identity': 1, review: 1 });
  });
});

describe('the Names admin tool', () => {
  const titles = (p: Permission[]) => adminToolsFor(viewer(p)).map((t) => t.title);

  it('is listed only for viewers holding both permissions its page checks', () => {
    expect(titles(['firm.admin.read', 'account.admin.read'])).toContain('Names');
    expect(titles(['firm.admin.read'])).not.toContain('Names');
    expect(titles(['account.admin.read'])).not.toContain('Names');
  });
});

describe('the service and export boundary', () => {
  const both: Permission[] = ['firm.admin.read', 'account.admin.read'];

  it('refuses a viewer missing either permission before reading anything', async () => {
    listFirmPlayerClashes.mockClear();
    for (const held of [[], ['firm.admin.read'], ['account.admin.read']] as Permission[][]) {
      await expect(getNameClashes(viewer(held), state())).rejects.toThrow();
      await expect(listNameClashesForExport(viewer(held), state(), 0, 10)).rejects.toThrow();
    }
    expect(listFirmPlayerClashes).not.toHaveBeenCalled();
  });

  it('refuses an anonymous viewer', async () => {
    const anon = { anon: true, permissions: [] } as unknown as Viewer;
    await expect(getNameClashes(anon, state())).rejects.toThrow();
  });

  it('applies the state in memory and pages the result', async () => {
    listFirmPlayerClashes.mockResolvedValue({
      rows: ['Cc', 'aa', 'Bb'].map((n, i) => ({ firmId: i + 1, firmName: n, firmArchived: false, playerUuid: `u${i}`, playerName: n })),
      truncated: false,
    });
    const page = await getNameClashes(viewer(both), state('limit=2'));
    expect(page.rows.map((r) => r.name)).toEqual(['aa', 'Bb']);
    expect(page).toMatchObject({ total: 3, all: 3, page: 1, truncated: [] });
    expect(page.rows[0]!.suggestedName).toBe('aa-Firm');
    const second = await listNameClashesForExport(viewer(both), state(), 2, 2);
    expect(second.rows.map((r) => r.name)).toEqual(['Cc']);
    expect(second.next).toBeNull();
    const first = await listNameClashesForExport(viewer(both), state(), 0, 2);
    expect(first.next).toBe(2);
  });

  it('registers the export with the page permissions', async () => {
    const dataset = getExport('name-clashes')!;
    expect(dataset).toBeDefined();
    const s = state();
    expect(await dataset.authorize(viewer(both), s)).toBe(true);
    expect(await dataset.authorize(viewer(['firm.admin.read']), s)).toBe(false);
    expect(await dataset.authorize(viewer(['account.admin.read']), s)).toBe(false);
    const keysOut = dataset.columns.map((c) => c.key);
    expect(keysOut).toEqual(expect.arrayContaining(['firm_id', 'player_uuid', 'proprietor_uuid', 'government_id', 'suggested_name', 'row_key']));
  });
});
