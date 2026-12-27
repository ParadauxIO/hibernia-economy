import { beforeEach, describe, expect, it, vi } from 'vitest';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import type { Viewer } from '@/lib/auth/viewer';
import type { Permission } from '@/lib/auth/policy';
import { parseEdition, parseRecap, personaOf, prettyJson } from '@/lib/wrapped';

// The recap format is the contract between ops/wrapped and Treasury; the sample
// file is the one Treasury's own contract test reads, so a format change that
// breaks this page breaks it here too. The SQL is checked against MariaDB in
// test/integration/wrapped.test.ts.
const samples = JSON.parse(readFileSync(resolve(process.cwd(), '../treasury/src/test/resources/wrapped/recap-samples.json'), 'utf8')) as
  { samples: { name: string; recap: unknown }[] };

describe('parseRecap', () => {
  it.each(samples.samples.map((s) => [s.name, s.recap] as const))('reads the real recap %s', (_name, recap) => {
    const parsed = parseRecap(JSON.stringify(recap));
    expect(parsed).not.toBeNull();
    expect(parsed?.screens.length).toBeGreaterThan(0);
    expect(personaOf(parsed)).toBe((recap as { screens: { title: string }[] }).screens.at(-1)?.title);
  });

  it('keeps each segment text and style, and draws an unknown style as plain text', () => {
    const recap = parseRecap(JSON.stringify({ v: 1, screens: [{ title: 'T', lines: [[{ t: 'a', s: 'money' }, { t: 'b', s: 'blink' }, { t: '<red>c' }]] }] }));
    expect(recap?.screens[0]?.lines[0]).toEqual([{ t: 'a', s: 'money' }, { t: 'b' }, { t: '<red>c' }]);
  });

  it.each([
    ['nothing', null],
    ['text that is not JSON', 'not json'],
    ['another version', JSON.stringify({ v: 2, screens: [] })],
    ['no screens', JSON.stringify({ v: 1 })],
    ['a screen without a title', JSON.stringify({ v: 1, screens: [{ lines: [] }] })],
    ['a line that is not a list', JSON.stringify({ v: 1, screens: [{ title: 'T', lines: ['x'] }] })],
    ['a segment without text', JSON.stringify({ v: 1, screens: [{ title: 'T', lines: [[{ s: 'hl' }]] }] })],
  ])('refuses %s', (_name, json) => {
    expect(parseRecap(json)).toBeNull();
  });

  it('has no persona without a recap', () => {
    expect(personaOf(null)).toBeNull();
    expect(personaOf({ v: 1, screens: [] })).toBeNull();
  });
});

describe('parseEdition', () => {
  it('takes a four digit year only', () => {
    expect(parseEdition('2026')).toBe(2026);
    for (const bad of [undefined, '', '26', '20260', '2026;', '-2026', 'abcd']) expect(parseEdition(bad)).toBeNull();
  });
});

describe('prettyJson', () => {
  it('formats JSON and passes unreadable text through', () => {
    expect(prettyJson('{"a":1}')).toBe('{\n  "a": 1\n}');
    expect(prettyJson('{oops')).toBe('{oops');
    expect(prettyJson(null)).toBeNull();
  });
});

const boundary = vi.hoisted(() => ({
  audit: { auditView: vi.fn() },
  sql: { countWrapped: vi.fn(), findWrapped: vi.fn(), listWrapped: vi.fn(), listWrappedEditions: vi.fn(), summariseWrapped: vi.fn() },
  ledger: { findAccount: vi.fn(), canReadAccount: vi.fn(), findTransactionAccountIds: vi.fn(), findReadableAccountIds: vi.fn() },
  firm: { findFirmByDisplayName: vi.fn(), findFirmById: vi.fn(), isFirmMember: vi.fn(), hasFirmFinancialAccess: vi.fn() },
}));
vi.mock('@/lib/audit', () => boundary.audit);
vi.mock('@/lib/sql/wrapped', () => boundary.sql);
vi.mock('@/lib/sql/ledger', () => boundary.ledger);
vi.mock('@/lib/sql/firm', () => boundary.firm);
vi.mock('@/lib/cache', () => ({ memo: (_key: string, _window: number, producer: () => unknown) => producer() }));

import { getWrappedDetail, getWrappedIndex } from '@/lib/services/wrapped';

type SignedIn = Extract<Viewer, { anon: false }>;
const viewer = (...permissions: Permission[]): SignedIn => ({
  anon: false, linked: true, keycloakSub: 'sub', minecraftUuid: '00000000-0000-0000-0000-00000000a1ce', minecraftName: 'Alice',
  role: 'custom', capabilities: ['custom'], permissions,
});
const query = { edition: null, q: '', sort: 'name', desc: false, page: 1 } as const;
const UUID = 'a3521f89-b5d0-4860-a0a0-5467f82e3233';

describe('the Wrapped service', () => {
  beforeEach(() => {
    vi.resetAllMocks();
    boundary.sql.listWrappedEditions.mockResolvedValue([{ edition: 2026, recaps: 2 }, { edition: 2025, recaps: 1 }]);
    boundary.sql.summariseWrapped.mockResolvedValue({ total: 2, short: 1, full: 1, withCaptions: 0, opened: 0, personas: [] });
    boundary.sql.countWrapped.mockResolvedValue(2);
    boundary.sql.listWrapped.mockResolvedValue([]);
  });

  it.each([
    ['the list', () => getWrappedIndex(viewer('player.read.all', 'audit.read'), query)],
    ['one recap', () => getWrappedDetail(viewer('player.read.all', 'account.read.all'), UUID, 2026)],
  ])('refuses %s without wrapped.read, before the database or the audit log is reached', async (_name, call) => {
    await expect(call()).rejects.toThrow();
    for (const fn of Object.values(boundary.sql)) expect(fn).not.toHaveBeenCalled();
    expect(boundary.audit.auditView).not.toHaveBeenCalled();
  });

  it('defaults to the newest edition and records the view', async () => {
    const index = await getWrappedIndex(viewer('wrapped.read'), query);
    expect(index.edition).toBe(2026);
    expect(boundary.sql.listWrapped).toHaveBeenCalledWith(expect.objectContaining({ edition: 2026 }));
    expect(boundary.audit.auditView).toHaveBeenCalledWith(expect.anything(), { path: '/admin/wrapped', targetType: 'global' });
  });

  it('falls back to the newest edition when the one asked for has no recaps', async () => {
    const index = await getWrappedIndex(viewer('wrapped.read'), { ...query, edition: 1999 });
    expect(index.edition).toBe(2026);
  });

  it('reads nothing when no edition is stored', async () => {
    boundary.sql.listWrappedEditions.mockResolvedValue([]);
    const index = await getWrappedIndex(viewer('wrapped.read'), query);
    expect(index).toMatchObject({ edition: null, summary: null, total: 0, rows: [] });
    expect(boundary.sql.listWrapped).not.toHaveBeenCalled();
  });

  it('records which player a recap view was for, and returns null for a missing recap', async () => {
    boundary.sql.findWrapped.mockResolvedValue(null);
    expect(await getWrappedDetail(viewer('wrapped.read'), UUID, 2026)).toBeNull();
    expect(boundary.audit.auditView).toHaveBeenCalledWith(expect.anything(), { path: '/admin/wrapped', targetType: 'player', targetId: UUID });
  });
});
