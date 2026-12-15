import 'server-only';
import { auditView } from '@/lib/audit';
import { requirePermission } from '@/lib/auth/access';
import { hasPermission } from '@/lib/auth/policy';
import type { Viewer } from '@/lib/auth/viewer';
import { ForbiddenError } from '@/lib/errors';
import { isFeatureEnabled } from '@/lib/featureFlags';
import { debitRows, debitSummary, governmentKey, type Scope } from '@/lib/sql/oversight';
import { listFinanceFirms } from '@/lib/sql/webhook';
import { meGate } from './me';

export type Params = Record<string, string | string[] | undefined>;
const text = (value: Params[string]) => typeof value === 'string' ? value.trim().slice(0, 100) : '';
export function pageNumber(params: Params) {
  const page = Number(text(params.page));
  return Number.isSafeInteger(page) && page > 0 && page < 1_000_000 ? page : 0;
}
function player(viewer: Viewer) {
  const gate = meGate(viewer);
  if (!gate.ok) throw new ForbiddenError();
  return gate.uuid;
}

export async function getDebits(viewer: Viewer, admin: boolean, params: Params) {
  if (admin) requirePermission(viewer, 'direct_debits.read');
  const uuid = admin ? null : player(viewer);
  if (!await isFeatureEnabled('business.direct_debits')) return null;
  const firms = uuid && (hasPermission(viewer, 'firm.financials.read') || hasPermission(viewer, 'firm.financials.read.all'))
    ? await listFinanceFirms(uuid) : [];
  const scope: Scope = !uuid ? { mode: 'admin' } : params.view === 'firm'
    ? { mode: 'firm', ids: firms.map(f => f.firmId) } : { mode: 'payer', uuid };
  const filter = {
    id: params.id === undefined ? '' : /^[1-9]\d{0,18}$/.test(text(params.id)) ? text(params.id) : '0',
    query: text(params.q), status: text(params.status), collection: params.id ? '' : text(params.collection),
    page: pageNumber(params),
  };
  if (admin || scope.mode === 'firm') await auditView(viewer, {
    path: admin ? '/admin/direct-debits' : '/me/direct-debits',
    targetType: filter.id ? 'direct_debit' : 'global', targetId: filter.id || null,
  });
  const [rows, summary] = await Promise.all([debitRows(scope, filter), admin && !filter.id ? debitSummary() : null]);
  return { ...rows, summary, filter, firmView: scope.mode === 'firm', hasFirms: firms.length > 0,
    manage: admin && hasPermission(viewer, 'direct_debits.manage') };
}

export async function getKey(viewer: Viewer, admin: boolean, id: string, page: number) {
  if (admin) requirePermission(viewer, 'api_keys.read');
  const owner = admin ? null : player(viewer);
  if (!/^[1-9]\d{0,9}$/.test(id) || !await isFeatureEnabled('treasury.government_api_keys')) return null;
  if (admin) await auditView(viewer, { path: '/admin/api-keys/[id]', targetType: 'api_key', targetId: id });
  return governmentKey(Number(id), owner, page);
}
