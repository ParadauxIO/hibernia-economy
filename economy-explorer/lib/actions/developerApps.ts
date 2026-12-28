'use server';
import { revalidatePath } from 'next/cache';
import { actionError } from '@/lib/actionError';
import { auditMutation } from '@/lib/audit';
import { requireLinkedViewer } from '@/lib/auth/linked';
import type { Viewer } from '@/lib/auth/viewer';
import { HOSTNAME, versionSchema } from '@/lib/developerApps/input';
import type { AppActionResult } from '@/lib/developerApps/result';
import { TERMS_VERSION } from '@/lib/developerApps/terms';
import { gatedPlayer, myProprietorFirms, requireOwnApp } from '@/lib/services/developerApps';
import * as rest from '@/lib/treasuryApps';
import { isId } from '@/lib/util/ids';
import { assertPublicHttpsUrl } from '@/lib/util/ssrf';

// A developer managing their own apps. Every action passes the gate and the
// ownership check before it looks at anything else the browser posted, and
// writes through treasury-rest-api. Audit rows never hold tokens, secrets or
// contact details.

const INVALID: AppActionResult = { ok: false, error: 'Invalid request.' };
const LIST = '/me/developer/apps';

const signedIn = () => requireLinkedViewer(LIST);

async function run(work: () => Promise<AppActionResult>): Promise<AppActionResult> {
  try {
    return await work();
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

/** Audits a change REST has made to one app and refreshes its pages. */
async function done(
  viewer: Viewer, appId: string, action: string, after: unknown, result: Omit<AppActionResult, 'ok' | 'note'> = {},
): Promise<AppActionResult> {
  const note = await auditMutation(viewer, {
    action: `developer_app.${action}`, path: `${LIST}/${appId}`, targetType: 'developer_app', targetId: appId,
    before: null, after,
  });
  revalidatePath(LIST);
  revalidatePath(`${LIST}/${appId}`);
  return { ok: true, ...result, ...(note ? { note } : {}) };
}

export async function createAppAction(fields: unknown, ownerFirmId: unknown): Promise<AppActionResult> {
  const viewer = await signedIn();
  await gatedPlayer(viewer);
  const parsed = versionSchema.safeParse(fields);
  if (!parsed.success) return { ok: false, error: parsed.error.issues[0]!.message };
  if (ownerFirmId !== null && !isId(ownerFirmId)) return INVALID;
  return run(async () => {
    if (ownerFirmId !== null && !(await myProprietorFirms(viewer)).some((f) => f.firmId === ownerFirmId)) {
      return { ok: false, error: 'You are not the proprietor of that firm.' };
    }
    const { appId } = await rest.createDeveloperApp({ ...parsed.data, ownerFirmId });
    return done(viewer, appId, 'create', { name: parsed.data.name, permissions: parsed.data.permissions, ownerFirmId }, { appId });
  });
}

export async function saveDraftAction(appId: string, fields: unknown): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  const parsed = versionSchema.safeParse(fields);
  if (!parsed.success) return { ok: false, error: parsed.error.issues[0]!.message };
  return run(async () => {
    await rest.saveAppDraft(app.publicId, parsed.data);
    const { name, permissions, returnUrl } = parsed.data;
    return done(viewer, app.publicId, 'update', { name, permissions, returnUrl });
  });
}

export async function submitAppAction(appId: string, acceptedTerms: unknown): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  if (acceptedTerms !== true) return { ok: false, error: 'Accept the developer terms to submit.' };
  return run(async () => {
    await rest.submitApp(app.publicId, TERMS_VERSION);
    return done(viewer, app.publicId, 'submit', { termsVersion: TERMS_VERSION });
  });
}

export async function deleteAppAction(appId: string): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  return run(async () => {
    await rest.deleteDeveloperApp(app.publicId);
    return done(viewer, app.publicId, 'delete', null);
  });
}

export async function createCredentialAction(appId: string): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  return run(async () => {
    const { credentialId, token } = await rest.createAppCredential(app.publicId);
    return done(viewer, app.publicId, 'credential.create', { credentialId }, { token });
  });
}

export async function revokeCredentialAction(appId: string, credentialId: number): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  if (!isId(credentialId)) return INVALID;
  return run(async () => {
    await rest.revokeAppCredential(app.publicId, credentialId);
    return done(viewer, app.publicId, 'credential.revoke', { credentialId });
  });
}

export async function addAddressAction(appId: string, cidr: unknown, label: unknown): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  // REST parses the range and refuses the ones that are too wide or not public.
  if (typeof cidr !== 'string' || !/^[0-9a-fA-F:./]{2,49}$/.test(cidr.trim())) {
    return { ok: false, error: 'Enter an IP address or range, such as 203.0.113.10 or 203.0.113.0/24.' };
  }
  if (typeof label !== 'string' || label.trim().length > 64) return { ok: false, error: 'The label can be at most 64 characters.' };
  return run(async () => {
    const added = await rest.addAppAddress(app.publicId, { cidr: cidr.trim(), label: label.trim() || null });
    return done(viewer, app.publicId, 'address.add', { addressId: added.addressId });
  });
}

export async function removeAddressAction(appId: string, addressId: number): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  if (!isId(addressId)) return INVALID;
  return run(async () => {
    await rest.removeAppAddress(app.publicId, addressId);
    return done(viewer, app.publicId, 'address.remove', { addressId });
  });
}

const hostName = (value: unknown) =>
  typeof value === 'string' && HOSTNAME.test(value.trim().toLowerCase()) ? value.trim().toLowerCase() : null;

export async function addDomainAction(appId: string, host: unknown): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  const domain = hostName(host);
  if (!domain) return { ok: false, error: 'Enter a domain name, such as shop.example.com.' };
  return run(async () => {
    await rest.addAppDomain(app.publicId, domain);
    return done(viewer, app.publicId, 'domain.add', { host: domain });
  });
}

export async function verifyDomainAction(appId: string, host: unknown): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  const domain = hostName(host);
  if (!domain) return INVALID;
  return run(async () => {
    const { verified } = await rest.verifyAppDomain(app.publicId, domain);
    return done(viewer, app.publicId, 'domain.verify', { host: domain, verified }, { verified });
  });
}

export async function saveAppWebhookAction(appId: string, targetUrl: unknown, active: unknown): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  if (typeof targetUrl !== 'string' || targetUrl.trim().length > 2048 || typeof active !== 'boolean') return INVALID;
  return run(async () => {
    const url = targetUrl.trim();
    await assertPublicHttpsUrl(url);
    const { secret } = await rest.setAppWebhook(app.publicId, { targetUrl: url, active });
    return done(viewer, app.publicId, 'webhook.save', { active }, secret ? { token: secret } : {});
  });
}

export async function rotateAppSecretAction(appId: string): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  return run(async () => {
    const { secret } = await rest.rotateAppWebhookSecret(app.publicId);
    return done(viewer, app.publicId, 'webhook.secret.rotate', null, { token: secret });
  });
}

export async function deleteAppWebhookAction(appId: string): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  return run(async () => {
    await rest.deleteAppWebhook(app.publicId);
    return done(viewer, app.publicId, 'webhook.delete', null);
  });
}

export async function testAppWebhookAction(appId: string): Promise<AppActionResult> {
  const viewer = await signedIn();
  const app = await requireOwnApp(viewer, appId);
  return run(async () => {
    await rest.testAppWebhook(app.publicId);
    return done(viewer, app.publicId, 'webhook.test', null);
  });
}
