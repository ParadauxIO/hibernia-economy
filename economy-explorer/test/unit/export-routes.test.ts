import { beforeEach, describe, expect, it, vi } from 'vitest';
import { NextRequest } from 'next/server';
import type { Viewer } from '@/lib/auth/viewer';
import { GET as firmStatements } from '@/app/firms/[firmName]/financials/export/route';
import { GET as datasetExport } from '@/app/api/export/[dataset]/route';
import { GET as govReportCsv } from '@/app/gov/reports/csv/route';

const mocks = vi.hoisted(() => ({
  getViewer: vi.fn(),
  findFirmByDisplayName: vi.fn(),
  hasFirmFinancialAccess: vi.fn(),
  auditFirmFinancialsRead: vi.fn(),
  auditView: vi.fn(),
  getFirmStatements: vi.fn(),
  getExport: vi.fn(),
  resolveTable: vi.fn(),
  takeExportSlot: vi.fn(),
  acquireExportRun: vi.fn(),
  releaseRun: vi.fn(),
  exportStream: vi.fn(),
  govScopeOrNull: vi.fn(),
  govSelection: vi.fn(),
  auditGovExport: vi.fn(),
  getMonthlyReport: vi.fn(),
}));

vi.mock('@/lib/auth/viewer', () => ({ getViewer: mocks.getViewer }));
// Real permission policy and real canViewFirmFinancials; only the lookups are replaced.
vi.mock('@/lib/sql/firm', () => ({
  findFirmByDisplayName: mocks.findFirmByDisplayName,
  hasFirmFinancialAccess: mocks.hasFirmFinancialAccess,
  findFirmById: vi.fn(),
  isFirmMember: vi.fn(),
}));
vi.mock('@/lib/sql/ledger', () => ({ findAccount: vi.fn(), canReadAccount: vi.fn(), findTransactionAccountIds: vi.fn() }));
vi.mock('@/lib/audit', () => ({ auditFirmFinancialsRead: mocks.auditFirmFinancialsRead, auditView: mocks.auditView }));
vi.mock('@/lib/services/firm', () => ({ getFirmStatements: mocks.getFirmStatements }));
vi.mock('@/lib/export/datasets', () => ({}));
vi.mock('@/lib/export/registry', () => ({ getExport: mocks.getExport, resolveTable: mocks.resolveTable }));
vi.mock('@/lib/export/rateLimit', () => ({ EXPORT_LIMIT: 10, takeExportSlot: mocks.takeExportSlot }));
vi.mock('@/lib/export/concurrency', () => ({ MAX_CONCURRENT_EXPORTS: 2, acquireExportRun: mocks.acquireExportRun }));
vi.mock('@/lib/export/stream', () => ({
  CONTENT_TYPES: { csv: 'text/csv', ndjson: 'application/x-ndjson', json: 'application/json' },
  ROW_CAP: 100000,
  exportStream: mocks.exportStream,
}));
vi.mock('@/lib/tables/core', () => ({
  parseTableState: () => ({ page: 1, cursor: null }),
  serializeTableState: () => '',
  stateCursor: () => null,
}));
vi.mock('@/lib/services/governmentScope', () => ({
  govScopeOrNull: mocks.govScopeOrNull,
  govSelection: mocks.govSelection,
  auditGovExport: mocks.auditGovExport,
}));
vi.mock('@/lib/services/government', () => ({
  getMonthlyReport: mocks.getMonthlyReport,
  reportCsv: () => [['unit', 'total'], ['All', '5.00']],
  reportMonths: () => ['2026-12-01', '2026-11-01'],
}));

const ANON: Viewer = { anon: true, role: null, capabilities: [], permissions: [], keycloakSub: null, minecraftUuid: null, minecraftName: null, linked: false };
const player = (permissions: Viewer['permissions'], minecraftUuid: string | null = 'uuid-alice'): Viewer => ({
  anon: false, keycloakSub: 'sub-alice', minecraftUuid, minecraftName: 'Alice', linked: !!minecraftUuid,
  role: 'player', capabilities: ['player'], permissions,
});

beforeEach(() => {
  vi.resetAllMocks();
});

describe('firm statements export', () => {
  const call = (name = 'Acme', query = '') =>
    firmStatements(new Request(`http://explorer.test/firms/${name}/financials/export${query}`), { params: Promise.resolve({ firmName: name }) });
  const statements = [{ month: '2026-12', revenue: [{ label: 'Sales', amount: '10.00' }], costs: [{ label: 'Wages', amount: '4.00' }], net: '6.00' }];

  beforeEach(() => {
    mocks.findFirmByDisplayName.mockResolvedValue({ firm_id: 7, display_name: 'Acme' });
    mocks.getFirmStatements.mockResolvedValue({ accounts: [{ account_id: 3, account_type: 'BUSINESS' }], statements });
  });

  it('answers 404 for an unknown firm before any permission check or read', async () => {
    mocks.findFirmByDisplayName.mockResolvedValue(null);
    mocks.getViewer.mockResolvedValue(ANON);
    expect((await call('Nope')).status).toBe(404);
    expect(mocks.getFirmStatements).not.toHaveBeenCalled();
  });

  it('answers 401 to an anonymous visitor', async () => {
    mocks.getViewer.mockResolvedValue(ANON);
    expect((await call()).status).toBe(401);
    expect(mocks.getFirmStatements).not.toHaveBeenCalled();
    expect(mocks.auditFirmFinancialsRead).not.toHaveBeenCalled();
  });

  it('answers 403 to a signed-in viewer with no finance access to the firm', async () => {
    mocks.getViewer.mockResolvedValue(player(['firm.financials.read']));
    mocks.hasFirmFinancialAccess.mockResolvedValue(false);
    expect((await call()).status).toBe(403);
    expect(mocks.hasFirmFinancialAccess).toHaveBeenCalledExactlyOnceWith(7, 'uuid-alice');
    expect(mocks.getFirmStatements).not.toHaveBeenCalled();
    expect(mocks.auditFirmFinancialsRead).not.toHaveBeenCalled();
  });

  it('answers 403 when finance access exists but the platform permission does not', async () => {
    mocks.getViewer.mockResolvedValue(player([]));
    mocks.hasFirmFinancialAccess.mockResolvedValue(true);
    expect((await call()).status).toBe(403);
    expect(mocks.getFirmStatements).not.toHaveBeenCalled();
  });

  it('answers 403 to an unlinked viewer', async () => {
    mocks.getViewer.mockResolvedValue(player(['firm.financials.read'], null));
    expect((await call()).status).toBe(403);
    expect(mocks.hasFirmFinancialAccess).not.toHaveBeenCalled();
  });

  it('serves a private, uncached CSV to a viewer with finance access', async () => {
    mocks.getViewer.mockResolvedValue(player(['firm.financials.read']));
    mocks.hasFirmFinancialAccess.mockResolvedValue(true);
    const res = await call();
    expect(res.status).toBe(200);
    expect(res.headers.get('content-type')).toBe('text/csv; charset=utf-8');
    expect(res.headers.get('cache-control')).toBe('private, no-store');
    expect(res.headers.get('content-disposition')).toBe('attachment; filename="acme-statements.csv"');
    expect(await res.text()).toContain('2026-12,revenue,Sales,10.00');
    expect(mocks.getFirmStatements).toHaveBeenCalledExactlyOnceWith(7);
  });

  it('serves JSON when asked and lets a platform-wide reader through without a firm relationship', async () => {
    mocks.getViewer.mockResolvedValue(player(['firm.financials.read.all'], null));
    const res = await call('Acme', '?format=json');
    expect(res.status).toBe(200);
    expect(await res.json()).toEqual(statements);
    expect(mocks.hasFirmFinancialAccess).not.toHaveBeenCalled();
  });
});

describe('dataset export', () => {
  const authorize = vi.fn();
  const call = () =>
    datasetExport(new NextRequest('http://explorer.test/api/export/things?format=csv'), { params: Promise.resolve({ dataset: 'things' }) });

  beforeEach(() => {
    mocks.getViewer.mockResolvedValue(player([]));
    mocks.getExport.mockReturnValue({ id: 'things', authorize });
    mocks.resolveTable.mockResolvedValue({ pagination: 'offset' });
    mocks.takeExportSlot.mockResolvedValue({ allowed: true, remaining: 9, retryAfterS: 0 });
    mocks.acquireExportRun.mockResolvedValue({ allowed: true, release: mocks.releaseRun });
    mocks.exportStream.mockReturnValue(new ReadableStream());
    authorize.mockReset().mockResolvedValue(true);
  });

  it('answers 401 to an anonymous visitor and 403 to an unlinked viewer, before looking up the dataset', async () => {
    mocks.getViewer.mockResolvedValue(ANON);
    expect((await call()).status).toBe(401);
    mocks.getViewer.mockResolvedValue(player([], null));
    expect((await call()).status).toBe(403);
    expect(mocks.getExport).not.toHaveBeenCalled();
    expect(mocks.takeExportSlot).not.toHaveBeenCalled();
  });

  it('answers 404 for an unknown dataset', async () => {
    mocks.getExport.mockReturnValue(undefined);
    expect((await call()).status).toBe(404);
    expect(mocks.takeExportSlot).not.toHaveBeenCalled();
  });

  it('answers 429 with Retry-After when the viewer is over the limit, and starts no stream', async () => {
    mocks.takeExportSlot.mockResolvedValue({ allowed: false, remaining: 0, retryAfterS: 42 });
    const res = await call();
    expect(res.status).toBe(429);
    expect(res.headers.get('retry-after')).toBe('42');
    expect(mocks.takeExportSlot).toHaveBeenCalledExactlyOnceWith('sub-alice');
    expect(mocks.exportStream).not.toHaveBeenCalled();
    expect(mocks.auditView).not.toHaveBeenCalled();
  });

  it('answers 429 while the viewer already has the most exports running, without spending a start', async () => {
    mocks.acquireExportRun.mockResolvedValue({ allowed: false, release: mocks.releaseRun });
    const res = await call();
    expect(res.status).toBe(429);
    expect(mocks.acquireExportRun).toHaveBeenCalledExactlyOnceWith('sub-alice');
    expect(mocks.takeExportSlot).not.toHaveBeenCalled();
    expect(mocks.exportStream).not.toHaveBeenCalled();
  });

  it('gives the running slot back when the start limit refuses the export', async () => {
    mocks.takeExportSlot.mockResolvedValue({ allowed: false, remaining: 0, retryAfterS: 3 });
    expect((await call()).status).toBe(429);
    expect(mocks.releaseRun).toHaveBeenCalledTimes(1);
  });

  it('holds the slot for the stream and gives it back when the stream closes', async () => {
    expect((await call()).status).toBe(200);
    expect(mocks.releaseRun).not.toHaveBeenCalled();
    const { onClose } = mocks.exportStream.mock.calls[0]![0] as { onClose: () => void };
    onClose();
    expect(mocks.releaseRun).toHaveBeenCalledTimes(1);
  });

  it('gives the slot back when the stream cannot be created', async () => {
    mocks.exportStream.mockImplementation(() => { throw new Error('boom'); });
    await expect(call()).rejects.toThrow('boom');
    expect(mocks.releaseRun).toHaveBeenCalledTimes(1);
  });

  it('checks authorisation before it spends a rate-limit slot', async () => {
    authorize.mockResolvedValue(false);
    const res = await call();
    expect(res.status).toBe(403);
    expect(mocks.takeExportSlot).not.toHaveBeenCalled();
    expect(mocks.acquireExportRun).not.toHaveBeenCalled();
    expect(mocks.exportStream).not.toHaveBeenCalled();
    expect(mocks.auditView).toHaveBeenCalledExactlyOnceWith(expect.anything(), expect.objectContaining({ outcome: 403 }));
  });

  it('streams and audits an authorised export within the limit', async () => {
    const res = await call();
    expect(res.status).toBe(200);
    expect(res.headers.get('x-ratelimit-remaining')).toBe('9');
    expect(mocks.auditView).toHaveBeenCalledExactlyOnceWith(expect.anything(), expect.objectContaining({ outcome: 200 }));
    expect(mocks.exportStream).toHaveBeenCalledTimes(1);
  });
});

describe('government report CSV', () => {
  const call = (query = '') => govReportCsv(new NextRequest(`http://explorer.test/gov/reports/csv${query}`));

  beforeEach(() => {
    mocks.govScopeOrNull.mockResolvedValue({ ids: [1] });
    mocks.govSelection.mockReturnValue({ ids: [1], key: 'all', label: 'All' });
    mocks.getMonthlyReport.mockResolvedValue({});
  });

  it('answers 403 and reads nothing when the viewer has no government scope', async () => {
    mocks.govScopeOrNull.mockResolvedValue(null);
    const res = await call();
    expect(res.status).toBe(403);
    expect(mocks.getMonthlyReport).not.toHaveBeenCalled();
    expect(mocks.auditGovExport).not.toHaveBeenCalled();
  });

  it('serves the selected month as a private CSV attachment and audits the export', async () => {
    const res = await call('?month=2026-11&unit=all');
    expect(res.status).toBe(200);
    expect(res.headers.get('content-type')).toBe('text/csv; charset=utf-8');
    expect(res.headers.get('cache-control')).toBe('private, no-store');
    expect(res.headers.get('content-disposition')).toBe('attachment; filename="gov-report-all-2026-11.csv"');
    expect(await res.text()).toBe('unit,total\r\nAll,5.00\r\n');
    expect(mocks.getMonthlyReport).toHaveBeenCalledExactlyOnceWith({ ids: [1] }, [1], '2026-11-01');
    expect(mocks.auditGovExport).toHaveBeenCalledExactlyOnceWith({ ids: [1] }, '/gov/reports/csv', 'gov-report');
  });

  it('falls back to the default month for one outside the report window', async () => {
    const res = await call('?month=1999-01');
    expect(res.headers.get('content-disposition')).toContain('2026-11.csv');
  });
});
