import { createHash } from 'node:crypto';
import type { CustomerLink } from '@/lib/developerApps/connectLink';
import 'server-only';
import { requireDeveloperApps } from '@/lib/developerApps/gate';
import type { Viewer } from '@/lib/auth/viewer';
import { NotFoundError } from '@/lib/errors';
import { isId, isUuid } from '@/lib/util/ids';
import {
  selectAddresses, selectApp, selectAppActivity, selectAppsFor, selectAppWebhook, selectCredentials, selectCustomers,
  selectDeliveries, selectDomains, selectGrantPayments, selectGrantsFor, selectNewestVersion, selectOwnedAccounts,
  selectKey, selectKeyLabels, selectLink, selectProprietorFirms, selectVerifiedHosts, selectVersionById,
  type AppRow, type GrantPaymentRow, type MyGrantRow, type VersionRow,
} from '@/lib/sql/developerApps';

// Developer apps as one player sees them. Every function passes the gate before
// it reads anything, and only returns rows that player owns.

/** The gate, then the signed-in player's UUID. */
export async function gatedPlayer(viewer: Viewer): Promise<string> {
  await requireDeveloperApps(viewer);
  if (viewer.anon || !viewer.minecraftUuid) throw new NotFoundError();
  return viewer.minecraftUuid;
}

/** An app the viewer is responsible for. Anything else, deleted apps included, is not found. */
export async function requireOwnApp(viewer: Viewer, appId: unknown): Promise<AppRow> {
  const player = await gatedPlayer(viewer);
  const app = isUuid(appId) ? await selectApp(appId) : null;
  if (!app || app.status === 'DELETED' || app.responsibleUuid !== player.toLowerCase()) throw new NotFoundError('App not found.');
  return app;
}

export async function listMyApps(viewer: Viewer) {
  return selectAppsFor(await gatedPlayer(viewer));
}

/** The firms the viewer may register an app for. */
export async function myProprietorFirms(viewer: Viewer) {
  return selectProprietorFirms(await gatedPlayer(viewer));
}

export async function loadOwnApp(viewer: Viewer, appId: string) {
  const app = await requireOwnApp(viewer, appId);
  const [version, live, credentials, addresses, domains, webhook, deliveries, customers, activity] = await Promise.all([
    selectNewestVersion(app.appId),
    app.liveVersionId === null ? null : selectVersionById(app.appId, app.liveVersionId),
    selectCredentials(app.appId),
    selectAddresses(app.appId),
    selectDomains(app.appId),
    selectAppWebhook(app.appId),
    selectDeliveries(app.appId),
    selectCustomers(app.appId),
    selectAppActivity(app.appId),
  ]);
  return { app, version, live, credentials, addresses, domains, webhook, deliveries, customers, activity };
}

/**
 * What a visitor may be asked to approve: the approved version, or, before any
 * approval, the newest version for the responsible player alone.
 */
export async function loadConnectTarget(viewer: Viewer, appId: unknown): Promise<{ app: AppRow; version: VersionRow }> {
  const player = await gatedPlayer(viewer);
  const app = isUuid(appId) ? await selectApp(appId) : null;
  if (!app || app.status === 'DELETED') throw new NotFoundError('App not found.');
  let version: VersionRow | null = null;
  if (app.liveVersionId !== null) version = await selectVersionById(app.appId, app.liveVersionId);
  else if (app.responsibleUuid === player.toLowerCase()) version = await selectNewestVersion(app.appId);
  if (!version) throw new NotFoundError('App not found.');
  return { app, version };
}

export async function connectAccounts(viewer: Viewer) {
  return selectOwnedAccounts(await gatedPlayer(viewer));
}

export async function customerLink(viewer: Viewer, app: AppRow, token: string): Promise<CustomerLink> {
  await gatedPlayer(viewer);
  const link = await selectLink(app.appId, createHash('sha256').update(token).digest());
  if (!link) return { state: 'invalid' };
  if (link.used) return { state: 'used' };
  if (link.expired) return { state: 'expired' };
  return { state: 'open', customerRef: link.customerRef };
}

export async function verifiedHosts(viewer: Viewer, app: AppRow) {
  await gatedPlayer(viewer);
  return selectVerifiedHosts(app.appId);
}

export type MyGrant = MyGrantRow & { payments: GrantPaymentRow[] };

/** Connected apps for the viewer and their firms. Payments are shown only for accounts they hold now. */
export async function listMyGrants(viewer: Viewer): Promise<MyGrant[]> {
  const grants = await selectGrantsFor(await gatedPlayer(viewer));
  const payments = await selectGrantPayments(grants.filter((g) => g.holdsAccount).map((g) => g.rowId));
  return grants.map((g) => ({ ...g, payments: payments.filter((p) => p.rowId === g.rowId) }));
}

/** A grant the viewer may revoke or lower, found among their own. */
export async function requireMyGrant(viewer: Viewer, grantId: unknown): Promise<MyGrantRow> {
  const player = await gatedPlayer(viewer);
  const grant = isUuid(grantId) ? (await selectGrantsFor(player)).find((g) => g.grantId === grantId.toLowerCase()) : undefined;
  if (!grant) throw new NotFoundError('Connected app not found.');
  return grant;
}

/** The names the player gave these keys. */
export async function myKeyLabels(viewer: Viewer, keyIds: readonly number[]) {
  await gatedPlayer(viewer);
  return selectKeyLabels(keyIds);
}

/** A key the viewer manages: their own personal key, or a business key of a firm they are the proprietor of. */
export async function requireMyKey(viewer: Viewer, keyId: unknown) {
  const player = await gatedPlayer(viewer);
  const key = isId(keyId) ? await selectKey(keyId) : null;
  const mine = key?.type === 'PERSONAL' ? key.ownerUuid === player.toLowerCase()
    : key?.type === 'BUSINESS' && (await selectProprietorFirms(player)).some((f) => f.firmId === key.firmId);
  if (!key || !mine) throw new NotFoundError('API key not found.');
  return key;
}
