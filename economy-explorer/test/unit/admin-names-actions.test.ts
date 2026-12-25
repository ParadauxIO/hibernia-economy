import { beforeEach, describe, expect, it, vi } from 'vitest';
import { getViewer } from '@/lib/auth/viewer';
import { auditMutation } from '@/lib/audit';
import { revalidatePath } from 'next/cache';
import { loadNameClashes } from '@/lib/services/names';
import { findNameHolders } from '@/lib/sql/names';
import { getFirmHeader, getFirmOperationState } from '@/lib/sql/firm';
import { TreasuryApiError, releaseFirmName, renameFirm, treasuryAdminConfigured } from '@/lib/treasury';
import { applyNameFixesAction, previewNameFixesAction } from '@/lib/actions/admin-names';
import type { ClashFirm, NameClash } from '@/lib/names/clashes';
import type { Permission } from '@/lib/auth/policy';

vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('next/cache', () => ({ revalidatePath: vi.fn() }));
vi.mock('@/lib/audit', () => ({ auditMutation: vi.fn() }));
vi.mock('@/lib/services/names', () => ({ loadNameClashes: vi.fn() }));
vi.mock('@/lib/sql/names', () => ({ findNameHolders: vi.fn() }));
vi.mock('@/lib/sql/firm', () => ({ findFirmByDisplayName: vi.fn(), findFirmById: vi.fn(), isFirmMember: vi.fn(), hasFirmFinancialAccess: vi.fn(), getFirmHeader: vi.fn(), getFirmOperationState: vi.fn() }));
vi.mock('@/lib/sql/ledger', () => ({ findAccount: vi.fn(), canReadAccount: vi.fn(), findTransactionAccountIds: vi.fn() }));
vi.mock('@/lib/treasury', async (importOriginal) => ({
  ...(await importOriginal<Record<string, unknown>>()),
  renameFirm: vi.fn(),
  releaseFirmName: vi.fn(),
  treasuryAdminConfigured: vi.fn(),
}));

const ALL: Permission[] = ['firm.admin.read', 'account.admin.read', 'firm.rename', 'firm.name.release'];
const as = (permissions: Permission[]) => vi.mocked(getViewer).mockResolvedValue({
  anon: false, linked: true, keycloakSub: 'operator', minecraftUuid: '00000000-0000-0000-0000-00000000a1ce', minecraftName: null,
  role: 'custom', capabilities: [], permissions,
});

const firm = (id: number, name: string, over: Partial<ClashFirm> = {}): ClashFirm => ({
  id, name, archived: false, createdAt: null, proprietorUuid: null, proprietorName: null, liveAccounts: 0, activeShops: 0, ...over,
});
const clash = (f: ClashFirm, over: Partial<NameClash> = {}): NameClash => ({
  key: `firm-player:${f.id}:p`, name: f.name, kind: 'firm-player', action: f.archived ? 'release-name' : 'rename-firm', firm: f,
  player: { uuid: 'p', name: f.name }, government: null, otherGovernment: null, sameOwner: false,
  linked: null, ownerIsPlayer: null, suggestedName: f.archived ? null : `${f.name}-Firm`, ...over,
});

const report = (clashes: NameClash[]) => vi.mocked(loadNameClashes).mockResolvedValue({ clashes, truncated: [], limit: 1000 });
const row = (key: string, newName?: string) => ({ kind: 'row' as const, key, ...(newName !== undefined && { newName }) });
const bulk = (action: 'rename-firm' | 'release-name', query = '') => ({ kind: 'bulk' as const, action, query });

beforeEach(() => {
  vi.resetAllMocks();
  as(ALL);
  vi.mocked(treasuryAdminConfigured).mockReturnValue(true);
  vi.mocked(findNameHolders).mockResolvedValue(new Map());
  vi.mocked(getFirmHeader).mockImplementation(async (id) => ({
    firm_id: id, display_name: `Firm${id}`, archived: 0, discord_url: null, hq_region: null, proprietor_uuid: 'owner', proprietor_name: null, total_balance: '0.00',
  }));
  vi.mocked(getFirmOperationState).mockResolvedValue({ nameReleased: false, taxExempt: false, accounts: [] });
  vi.mocked(renameFirm).mockImplementation(async (id, name) => ({ firmId: id, displayName: name, archived: false, renamedAccountIds: [id * 10] }));
  vi.mocked(releaseFirmName).mockImplementation(async (id) => ({ firmId: id, proprietorUuid: 'owner', nameReleased: true, taxExempt: false, accountIds: [] }));
});

describe('permissions', () => {
  it('needs both read permissions, and the permission for the fix being asked for', async () => {
    report([clash(firm(1, 'Acme')), clash(firm(2, 'Beta', { archived: true }))]);
    as(['firm.admin.read', 'account.admin.read', 'firm.name.release']);
    await expect(previewNameFixesAction(row('firm-player:1:p'))).rejects.toThrow('Forbidden');
    await expect(applyNameFixesAction({ selection: row('firm-player:1:p'), expected: [{ firmId: 1, action: 'rename-firm', newName: 'Acme-Firm' }], confirmation: 'Acme' })).rejects.toThrow('Forbidden');
    expect((await previewNameFixesAction(row('firm-player:2:p'))).ok).toBe(true);

    as(['firm.admin.read', 'account.admin.read', 'firm.rename']);
    await expect(previewNameFixesAction(bulk('release-name'))).rejects.toThrow('Forbidden');

    for (const missing of ['firm.admin.read', 'account.admin.read'] as const) {
      as(ALL.filter((p) => p !== missing));
      await expect(previewNameFixesAction(bulk('rename-firm'))).rejects.toThrow('Forbidden');
    }
    expect(renameFirm).not.toHaveBeenCalled();
    expect(releaseFirmName).not.toHaveBeenCalled();
  });
});

describe('the dry run', () => {
  it('returns the plan for one row and changes nothing', async () => {
    report([clash(firm(1, 'Acme'))]);
    const result = await previewNameFixesAction(row('firm-player:1:p'));
    expect(result).toMatchObject({
      ok: true, single: true, confirmation: 'Acme', capped: false,
      plan: { fixes: [{ firmId: 1, action: 'rename-firm', newName: 'Acme-Firm' }], skipped: [] },
    });
    expect(renameFirm).not.toHaveBeenCalled();
    expect(auditMutation).not.toHaveBeenCalled();
    expect(revalidatePath).not.toHaveBeenCalled();
  });

  it('plans a staff-typed name, and rejects one that is held, naming the holder', async () => {
    report([clash(firm(1, 'Acme'))]);
    vi.mocked(findNameHolders).mockResolvedValue(new Map([['Taken', [{ kind: 'player', uuid: 'u', name: 'Taken' }]]]));
    expect(await previewNameFixesAction(row('firm-player:1:p', 'Acme Ltd'))).toMatchObject({ plan: { fixes: [{ newName: 'Acme Ltd' }] } });
    expect(findNameHolders).toHaveBeenLastCalledWith(['Acme Ltd']);
    const taken = await previewNameFixesAction(row('firm-player:1:p', 'Taken'));
    expect(taken).toMatchObject({ ok: true, plan: { fixes: [], skipped: [{ reason: 'name-taken' }] } });
  });

  it('derives a bulk selection from the table filters, once per firm, and words the confirmation with the count', async () => {
    report([
      clash(firm(1, 'Acme')),
      clash(firm(1, 'Acme'), { key: 'government-firm:9:1', kind: 'government-firm' }),
      clash(firm(2, 'Alpine')),
      clash(firm(3, 'Beta')),
      clash(firm(4, 'Acorn', { archived: true })),
    ]);
    const result = await previewNameFixesAction(bulk('rename-firm', 'q=ac'));
    expect(result).toMatchObject({ ok: true, single: false, matching: 1, confirmation: 'RENAME 1 FIRM' });
    const all = await previewNameFixesAction(bulk('rename-firm'));
    expect(all).toMatchObject({ matching: 3, confirmation: 'RENAME 3 FIRMS' });
    expect(await previewNameFixesAction(bulk('release-name'))).toMatchObject({ matching: 1, confirmation: 'RELEASE 1 NAME' });
  });

  it('caps a bulk request at 200 firms and says how many matched', async () => {
    report(Array.from({ length: 250 }, (_, i) => clash(firm(i + 1, `Firm${String(i).padStart(3, '0')}`))));
    const result = await previewNameFixesAction(bulk('rename-firm'));
    expect(result).toMatchObject({ ok: true, matching: 250, capped: true, cap: 200, confirmation: 'RENAME 200 FIRMS' });
    expect(result.ok && result.plan.fixes).toHaveLength(200);
  });

  it('reports rows it cannot fix, and rejects a malformed selection', async () => {
    report([clash(firm(1, 'Acme'), { action: 'review' })]);
    expect(await previewNameFixesAction(row('firm-player:1:p'))).toMatchObject({ ok: false, error: expect.stringContaining('cannot be fixed') });
    expect(await previewNameFixesAction(row('nope'))).toMatchObject({ ok: false });
    expect(await previewNameFixesAction({ kind: 'bulk', action: 'link-identity', query: '' })).toEqual({ ok: false, error: 'Invalid selection.' });
    expect(await previewNameFixesAction(null)).toEqual({ ok: false, error: 'Invalid selection.' });
  });
});

describe('applying a previewed plan', () => {
  const one = (confirmation: string) => ({
    selection: row('firm-player:1:p'),
    expected: [{ firmId: 1, action: 'rename-firm' as const, newName: 'Acme-Firm' }],
    confirmation,
  });

  it('needs the exact firm name for one row, and does nothing without it', async () => {
    report([clash(firm(1, 'Acme'))]);
    expect(await applyNameFixesAction(one('acme'))).toMatchObject({ ok: false, error: 'Retype the firm name exactly.' });
    expect(renameFirm).not.toHaveBeenCalled();
    expect(auditMutation).not.toHaveBeenCalled();
  });

  it('renames with the corporate account flag, audits the firm and revalidates', async () => {
    report([clash(firm(1, 'Acme'))]);
    vi.mocked(getFirmHeader).mockResolvedValue({ firm_id: 1, display_name: 'Acme', archived: 0, discord_url: null, hq_region: null, proprietor_uuid: 'o', proprietor_name: null, total_balance: '5.00' });
    const result = await applyNameFixesAction(one(' Acme '));
    expect(renameFirm).toHaveBeenCalledWith(1, 'Acme-Firm', { renameCorporateAccount: true });
    expect(result).toMatchObject({
      ok: true, applied: 1, failed: 0, changed: 0,
      results: [{ firmId: 1, status: 'applied', newName: 'Acme-Firm', labels: { state: 'renamed', accountIds: [10] } }],
    });
    expect(auditMutation).toHaveBeenCalledTimes(1);
    expect(auditMutation).toHaveBeenCalledWith(expect.anything(), expect.objectContaining({
      action: 'firm.rename', path: '/admin/names/rename', targetType: 'firm', targetId: 1,
      before: { displayName: 'Acme' }, after: { displayName: 'Acme-Firm', renamedAccountIds: [10] },
    }));
    expect(revalidatePath).toHaveBeenCalledWith('/admin/names');
    expect(revalidatePath).toHaveBeenCalledWith('/admin/firms');
  });

  it('tells staff when the REST API is too old to have renamed the account label', async () => {
    report([clash(firm(1, 'Acme'))]);
    vi.mocked(renameFirm).mockResolvedValue({ firmId: 1, displayName: 'Acme-Firm', archived: false });
    const result = await applyNameFixesAction(one('Acme'));
    expect(result).toMatchObject({ ok: true, applied: 1, results: [{ status: 'applied', labels: { state: 'unconfirmed' } }] });
    // An empty list is an answer, not a missing one.
    vi.mocked(renameFirm).mockResolvedValue({ firmId: 1, displayName: 'Acme-Firm', archived: false, renamedAccountIds: [] });
    expect(await applyNameFixesAction(one('Acme'))).toMatchObject({ results: [{ labels: { state: 'renamed', accountIds: [] } }] });
  });

  it('stops a bulk rename at the first firm an older REST API renames without its label', async () => {
    report([clash(firm(1, 'Acme')), clash(firm(2, 'Beta')), clash(firm(3, 'Cog'))]);
    vi.mocked(renameFirm).mockImplementation(async (id, name) => ({ firmId: id, displayName: name, archived: false }));
    const result = await applyNameFixesAction({
      selection: bulk('rename-firm'),
      expected: [1, 2, 3].map((id, i) => ({ firmId: id, action: 'rename-firm' as const, newName: `${['Acme', 'Beta', 'Cog'][i]}-Firm` })),
      confirmation: 'RENAME 3 FIRMS',
    });
    expect(renameFirm).toHaveBeenCalledTimes(1);
    expect(renameFirm).toHaveBeenCalledWith(1, 'Acme-Firm', { renameCorporateAccount: true });
    expect(result).toMatchObject({
      ok: true, applied: 1, failed: 0, changed: 0, notAttempted: 2,
      results: [
        { firmId: 1, status: 'applied', labels: { state: 'unconfirmed' } },
        { firmId: 2, status: 'not-attempted' },
        { firmId: 3, status: 'not-attempted' },
      ],
    });
    expect(auditMutation).toHaveBeenCalledTimes(1);
  });

  it('releases a name and audits it like the firm page does', async () => {
    report([clash(firm(2, 'Beta', { archived: true }))]);
    const result = await applyNameFixesAction({
      selection: row('firm-player:2:p'), expected: [{ firmId: 2, action: 'release-name', newName: null }], confirmation: 'Beta',
    });
    expect(releaseFirmName).toHaveBeenCalledWith(2);
    expect(result).toMatchObject({ ok: true, applied: 1, results: [{ status: 'applied', action: 'release-name' }] });
    expect(auditMutation).toHaveBeenCalledWith(expect.anything(), expect.objectContaining({
      action: 'firm.name.release', path: '/admin/names/release', targetId: 2,
      before: expect.objectContaining({ displayName: 'Firm2', nameReleased: false }),
      after: expect.objectContaining({ result: expect.objectContaining({ nameReleased: true }) }),
    }));
  });

  it('needs the count phrase for bulk and applies in order, isolating a failure from the rest', async () => {
    report([clash(firm(1, 'Acme')), clash(firm(2, 'Beta')), clash(firm(3, 'Cog'))]);
    const bulkApply = (confirmation: string) => applyNameFixesAction({
      selection: bulk('rename-firm'),
      expected: [1, 2, 3].map((id, i) => ({ firmId: id, action: 'rename-firm' as const, newName: `${['Acme', 'Beta', 'Cog'][i]}-Firm` })),
      confirmation,
    });
    expect(await bulkApply('RENAME 2 FIRMS')).toMatchObject({ ok: false, error: 'Type RENAME 3 FIRMS exactly to confirm.' });
    expect(renameFirm).not.toHaveBeenCalled();

    const order: number[] = [];
    vi.mocked(renameFirm).mockImplementation(async (id, name) => {
      order.push(id);
      if (id === 2) throw new TreasuryApiError("A firm named 'Beta-Firm' already exists.", 409, 'NAME_TAKEN');
      return { firmId: id, displayName: name, archived: false, renamedAccountIds: [] };
    });
    const result = await bulkApply('RENAME 3 FIRMS');
    expect(order).toEqual([1, 2, 3]);
    expect(result).toMatchObject({ ok: true, applied: 2, failed: 1, changed: 0 });
    expect(result.ok && result.results[1]).toMatchObject({
      firmId: 2, status: 'failed', error: "A firm named 'Beta-Firm' already exists.", httpStatus: 409, code: 'NAME_TAKEN',
    });
    expect(auditMutation).toHaveBeenCalledTimes(2);
    expect(vi.mocked(auditMutation).mock.calls.map((c) => c[1].targetId)).toEqual([1, 3]);
  });

  it('records a failure that is not an API error without a status', async () => {
    report([clash(firm(1, 'Acme'))]);
    vi.mocked(renameFirm).mockRejectedValue(new Error('fetch failed'));
    expect(await applyNameFixesAction(one('Acme'))).toMatchObject({ ok: true, failed: 1, results: [{ status: 'failed', error: 'fetch failed', httpStatus: null, code: null }] });
    expect(auditMutation).not.toHaveBeenCalled();
  });

  it('does not apply what changed since the preview', async () => {
    report([clash(firm(1, 'Acme'), { suggestedName: 'Acme-Firm' }), clash(firm(2, 'Beta')), clash(firm(3, 'Cog', { archived: true, liveAccounts: 1 }))]);
    const result = await applyNameFixesAction({
      selection: bulk('rename-firm'),
      expected: [
        { firmId: 1, action: 'rename-firm', newName: 'Acme-Old' }, // a different name was previewed
        { firmId: 2, action: 'rename-firm', newName: 'Beta-Firm' },
        { firmId: 77, action: 'rename-firm', newName: 'Gone-Firm' }, // no longer in the list
      ],
      confirmation: 'RENAME 3 FIRMS',
    });
    expect(renameFirm).toHaveBeenCalledTimes(1);
    expect(renameFirm).toHaveBeenCalledWith(2, 'Beta-Firm', { renameCorporateAccount: true });
    expect(result).toMatchObject({ ok: true, applied: 1, changed: 2 });
    expect(result.ok && result.results.filter((r) => r.status === 'changed').map((r) => r.firmId)).toEqual([1, 77]);
  });

  it('applies only previewed firms, never extra ones the fresh plan has', async () => {
    report([clash(firm(1, 'Acme')), clash(firm(2, 'Beta'))]);
    await applyNameFixesAction({ selection: bulk('rename-firm'), expected: [{ firmId: 1, action: 'rename-firm', newName: 'Acme-Firm' }], confirmation: 'RENAME 1 FIRM' });
    expect(renameFirm).toHaveBeenCalledTimes(1);
    expect(renameFirm).toHaveBeenCalledWith(1, 'Acme-Firm', expect.anything());
  });

  it('refuses a name that was taken between the preview and the apply', async () => {
    report([clash(firm(1, 'Acme'))]);
    vi.mocked(findNameHolders).mockResolvedValue(new Map([['Acme-Firm', [{ kind: 'player', uuid: 'u', name: 'Acme-Firm' }]]]));
    const result = await applyNameFixesAction(one('Acme'));
    expect(renameFirm).not.toHaveBeenCalled();
    expect(result).toMatchObject({ ok: true, changed: 1, results: [{ status: 'changed', message: expect.stringContaining('already held by a player') }] });
  });

  it('still reports the change when the audit log write fails', async () => {
    report([clash(firm(1, 'Acme'))]);
    vi.mocked(auditMutation).mockRejectedValue(new Error('audit down'));
    expect(await applyNameFixesAction(one('Acme'))).toMatchObject({ ok: true, applied: 1, failed: 0, results: [{ status: 'applied', warning: expect.stringContaining('audit down') }] });
  });

  it('refuses when the REST API is not configured, before touching anything', async () => {
    report([clash(firm(1, 'Acme'))]);
    vi.mocked(treasuryAdminConfigured).mockReturnValue(false);
    expect(await applyNameFixesAction(one('Acme'))).toMatchObject({ ok: false, error: expect.stringContaining('not configured') });
    expect(renameFirm).not.toHaveBeenCalled();
  });

  it('rejects malformed, duplicated and oversized requests', async () => {
    report([clash(firm(1, 'Acme'))]);
    expect(await applyNameFixesAction({})).toEqual({ ok: false, error: 'Invalid request.' });
    const dup = { firmId: 1, action: 'rename-firm' as const, newName: 'Acme-Firm' };
    expect(await applyNameFixesAction({ selection: bulk('rename-firm'), expected: [dup, dup], confirmation: 'RENAME 2 FIRMS' })).toEqual({ ok: false, error: 'Invalid request.' });
    const many = Array.from({ length: 201 }, (_, i) => ({ firmId: i + 1, action: 'rename-firm' as const, newName: `N${i}` }));
    expect(await applyNameFixesAction({ selection: bulk('rename-firm'), expected: many, confirmation: 'RENAME 201 FIRMS' })).toEqual({ ok: false, error: 'Invalid request.' });
    // One row may only ever apply to its own firm.
    expect(await applyNameFixesAction({ selection: row('firm-player:1:p'), expected: [{ ...dup, firmId: 2 }], confirmation: 'Acme' })).toEqual({ ok: false, error: 'Invalid request.' });
    expect(renameFirm).not.toHaveBeenCalled();
  });
});
