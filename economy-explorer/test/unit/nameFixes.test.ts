import { describe, expect, it } from 'vitest';
import type { ClashFirm, NameClash } from '@/lib/names/clashes';
import {
  bulkConfirmationPhrase,
  firmIdsFor,
  namesToCheck,
  planNameFixes,
  type FixRequest,
  type NameHolder,
} from '@/lib/names/fixes';

const firm = (id: number, name: string, over: Partial<ClashFirm> = {}): ClashFirm => ({
  id, name, archived: false, createdAt: null, proprietorUuid: null, proprietorName: null, liveAccounts: 0, activeShops: 0, ...over,
});
const clash = (key: string, f: ClashFirm, over: Partial<NameClash> = {}): NameClash => ({
  key, name: f.name, kind: 'firm-player', action: f.archived ? 'release-name' : 'rename-firm', firm: f,
  player: { uuid: 'p', name: f.name }, government: null, otherGovernment: null, sameOwner: false,
  linked: null, ownerIsPlayer: null, suggestedName: f.archived ? null : `${f.name}-Firm`, ...over,
});
const rename = (firmId: number, newName?: string): FixRequest => ({ firmId, action: 'rename-firm', newName });
const release = (firmId: number): FixRequest => ({ firmId, action: 'release-name' });
const noHolders = new Map<string, NameHolder[]>();

describe('planning renames', () => {
  const clashes = [clash('a', firm(1, 'Acme')), clash('b', firm(2, 'Beta'))];

  it('uses the suggested name', () => {
    expect(planNameFixes(clashes, [rename(1), rename(2)], noHolders)).toEqual({
      fixes: [
        { firmId: 1, firmName: 'Acme', action: 'rename-firm', newName: 'Acme-Firm' },
        { firmId: 2, firmName: 'Beta', action: 'rename-firm', newName: 'Beta-Firm' },
      ],
      skipped: [],
    });
  });

  it('prefers the staff-typed name, trimmed, over the suggestion', () => {
    expect(planNameFixes(clashes, [rename(1, '  Acme Trading ')], noHolders).fixes).toEqual([
      { firmId: 1, firmName: 'Acme', action: 'rename-firm', newName: 'Acme Trading' },
    ]);
  });

  it('plans a firm that appears in two rows once', () => {
    const twice = [clash('a', firm(1, 'Acme')), clash('g', firm(1, 'Acme'), { kind: 'government-firm', player: null })];
    const plan = planNameFixes(twice, [rename(1), rename(1)], noHolders);
    expect(plan.fixes).toHaveLength(1);
    expect(plan.skipped).toHaveLength(0);
    expect(firmIdsFor(twice, 'rename-firm')).toEqual([1]);
  });

  it('skips a firm with no suggested name and says to choose one', () => {
    const none = [clash('a', firm(1, 'Acme'), { suggestedName: null })];
    const plan = planNameFixes(none, [rename(1)], noHolders);
    expect(plan.fixes).toEqual([]);
    expect(plan.skipped).toEqual([expect.objectContaining({ firmId: 1, firmName: 'Acme', reason: 'no-suggestion', message: expect.stringContaining('Choose a new name') })]);
    // ... but a typed name unblocks it.
    expect(planNameFixes(none, [rename(1, 'Acme Ltd')], noHolders).fixes).toHaveLength(1);
  });

  it('skips a firm that no longer clashes', () => {
    const plan = planNameFixes(clashes, [rename(99)], noHolders);
    expect(plan.skipped).toEqual([expect.objectContaining({ firmId: 99, firmName: null, reason: 'no-longer-clashes' })]);
  });

  it('skips a name that breaks the firm name rules', () => {
    for (const bad of ['A', '1Acme', 'Acme!', 'x'.repeat(33)]) {
      const plan = planNameFixes(clashes, [rename(1, bad)], noHolders);
      expect(plan.skipped, bad).toEqual([expect.objectContaining({ reason: 'invalid-name' })]);
      expect(plan.fixes).toEqual([]);
    }
  });

  it('skips a name that is held, naming the holder', () => {
    const held = (holder: NameHolder) => planNameFixes(clashes, [rename(1, 'Taken')], new Map([['Taken', [holder]]]));
    expect(held({ kind: 'player', uuid: 'u', name: 'Taken' }).skipped[0]).toMatchObject({ reason: 'name-taken', message: expect.stringContaining('a player (Taken)') });
    expect(held({ kind: 'firm', id: 7 }).skipped[0]?.message).toContain('firm #7');
    expect(held({ kind: 'government', id: 3 }).skipped[0]?.message).toContain('government account #3');
  });

  it('does not count the firm itself as the holder of its own new name', () => {
    const plan = planNameFixes(clashes, [rename(1, 'ACME-Firm')], new Map([['ACME-Firm', [{ kind: 'firm', id: 1 }]]]));
    expect(plan.fixes).toHaveLength(1);
  });

  it('skips a second firm renamed to the same name in one change, ignoring case', () => {
    const plan = planNameFixes(clashes, [rename(1, 'Shared'), rename(2, 'SHARED')], noHolders);
    expect(plan.fixes.map((f) => f.firmId)).toEqual([1]);
    expect(plan.skipped).toEqual([expect.objectContaining({ firmId: 2, reason: 'duplicate-name' })]);
  });

  it('says to release instead when the firm has been disbanded since', () => {
    const gone = [clash('a', firm(1, 'Acme', { archived: true }))];
    expect(planNameFixes(gone, [rename(1)], noHolders).skipped).toEqual([expect.objectContaining({ reason: 'state-changed', message: expect.stringContaining('Release') })]);
  });
});

describe('planning releases', () => {
  it('releases a disbanded firm with no live accounts', () => {
    const clashes = [clash('a', firm(1, 'Acme', { archived: true }))];
    expect(planNameFixes(clashes, [release(1)], noHolders)).toEqual({
      fixes: [{ firmId: 1, firmName: 'Acme', action: 'release-name', newName: null }],
      skipped: [],
    });
  });

  it('skips a disbanded firm that still has live accounts and points to its page', () => {
    const clashes = [clash('a', firm(1, 'Acme', { archived: true, liveAccounts: 2 }))];
    const plan = planNameFixes(clashes, [release(1)], noHolders);
    expect(plan.fixes).toEqual([]);
    expect(plan.skipped[0]).toMatchObject({ reason: 'live-accounts', message: expect.stringMatching(/2 live accounts.*firm's page/) });
  });

  it('says to rename instead when the firm is active', () => {
    const clashes = [clash('a', firm(1, 'Acme'))];
    expect(planNameFixes(clashes, [release(1)], noHolders).skipped).toEqual([expect.objectContaining({ reason: 'state-changed', message: expect.stringContaining('Rename') })]);
  });
});

describe('helpers', () => {
  it('lists the names whose holders must be looked up: typed names and suggestions, for renames only', () => {
    const clashes = [clash('a', firm(1, 'Acme')), clash('b', firm(2, 'Beta', { archived: true })), clash('c', firm(3, 'Cog'))];
    expect(namesToCheck(clashes, [rename(1), release(2), rename(3, 'Cogs')])).toEqual(['Acme-Firm', 'Cogs']);
  });

  it('keeps firm ids distinct and in order, for one action', () => {
    const clashes = [clash('a', firm(2, 'B')), clash('b', firm(1, 'A')), clash('c', firm(2, 'B')), clash('d', firm(3, 'C', { archived: true }))];
    expect(firmIdsFor(clashes, 'rename-firm')).toEqual([2, 1]);
    expect(firmIdsFor(clashes, 'release-name')).toEqual([3]);
  });

  it('words the bulk confirmation with the count', () => {
    expect(bulkConfirmationPhrase('rename-firm', 102)).toBe('RENAME 102 FIRMS');
    expect(bulkConfirmationPhrase('rename-firm', 1)).toBe('RENAME 1 FIRM');
    expect(bulkConfirmationPhrase('release-name', 59)).toBe('RELEASE 59 NAMES');
  });
});
