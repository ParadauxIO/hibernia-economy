'use server';
import { revalidatePath } from 'next/cache';
import { requireLinkedViewer } from '@/lib/auth/linked';
import {
  setRateLimitOverride,
  clearRateLimitOverride,
  revokeApiKey,
  rotateApiKey,
} from '@/lib/treasury';
import { auditMutation } from '@/lib/audit';
import { readAfter } from '@/lib/auditAfter';
import {
  updateGroupMetadata,
  createGroup,
  deleteGroup,
  getGroup,
  isManualMember,
  setGroupCapabilities,
  setGroupSyncSource,
  setLuckpermsNode,
  addManualMember,
  removeManualMember,
  resolvePlayerUuid,
  type GroupSummary,
} from '@/lib/services/group';
import { findAdminApiKey, findRateLimitOverride } from '@/lib/sql/admin';
import { requirePermission } from '@/lib/auth/access';
import { isId, isUuid } from '@/lib/util/ids';
import { actionError } from '@/lib/actionError';

// Every action records an audit row with the values before and after the change
// (lib/audit.ts auditMutation). The before value is read just before the write;
// the after value is what the write returned or a fresh read of the same thing.

/** `note` is set when the change was made but its audit row could not be written (lib/audit AUDIT_NOTE). */
type ActionResult = { ok: boolean; error?: string; note?: string };

const withNote = (note: string | null): { note?: string } => (note ? { note } : {});

function failure(e: unknown): ActionResult {
  return { ok: false, error: actionError(e) };
}

// An action receives whatever its caller posts, so each one checks the ids it was
// given before it reads or changes anything.
const INVALID: ActionResult = { ok: false, error: 'Invalid request.' };

/** The parts of a group an admin can change, as recorded in the audit log. */
function groupSnapshot(g: GroupSummary | null) {
  if (!g) return null;
  return {
    name: g.name,
    description: g.description,
    roles: g.capabilities,
    luckpermsNode: g.luckpermsNode,
    syncSources: Object.fromEntries(g.syncSources.map((s) => [s.source, s.selector])),
    members: g.memberCount,
  };
}

// ---- Group RBAC management -------------------------------------------------

export async function createGroupAction(args: { name: string; description: string | null }): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'groups.create');
  try {
    const name = args.name.trim();
    if (!name) return { ok: false, error: 'Name is required.' };
    const description = args.description?.trim() || null;
    await createGroup({ name, description, createdBy: viewer.minecraftUuid }, (trx, groupId) => auditMutation(viewer, {
      action: 'group.create', path: '/admin/groups/create', targetType: 'group', targetId: groupId || name,
      before: null, after: { name, description },
    }, trx));
    revalidatePath('/admin/groups');
    return { ok: true };
  } catch (e) {
    return failure(e);
  }
}

export async function deleteGroupAction(groupId: number): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'groups.delete');
  if (!isId(groupId)) return INVALID;
  try {
    const before = groupSnapshot(await getGroup(groupId));
    await deleteGroup(groupId, (trx) => auditMutation(viewer, { action: 'group.delete', path: '/admin/groups/delete', targetType: 'group', targetId: groupId, before, after: null }, trx));
    revalidatePath('/admin/groups');
    return { ok: true };
  } catch (e) {
    return failure(e);
  }
}

export async function setGroupCapabilitiesAction(groupId: number, capabilities: string[]): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'groups.roles.update');
  if (!isId(groupId)) return INVALID;
  try {
    const before = (await getGroup(groupId))?.capabilities ?? null;
    await setGroupCapabilities(groupId, capabilities, (trx) => auditMutation(viewer, {
      action: 'group.roles.update', path: '/admin/groups/capabilities', targetType: 'group', targetId: groupId,
      before: before && { roles: before }, after: { roles: [...new Set(capabilities)].sort() },
    }, trx));
    revalidatePath(`/admin/groups/${groupId}`);
    revalidatePath('/admin/groups');
    return { ok: true };
  } catch (e) {
    return failure(e);
  }
}

export async function setLuckpermsNodeAction(groupId: number, node: string | null): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'groups.sync.update');
  if (!isId(groupId)) return INVALID;
  try {
    const before = await getGroup(groupId);
    await setLuckpermsNode(groupId, node?.trim() || null, async (trx) => {
      const after = await getGroup(groupId, trx);
      await auditMutation(viewer, {
        action: 'group.sync.update', path: '/admin/groups/luckperms-node', targetType: 'group', targetId: groupId,
        before: before && { luckpermsNode: before.luckpermsNode, syncedMembers: before.luckpermsMemberCount },
        after: after && { luckpermsNode: after.luckpermsNode, syncedMembers: after.luckpermsMemberCount },
      }, trx);
    });
    revalidatePath(`/admin/groups/${groupId}`);
    revalidatePath('/admin/groups');
    return { ok: true };
  } catch (e) {
    return failure(e);
  }
}

/** Set or clear a group's firm (`business`) or region (`realty`) source. */
export async function setGroupSyncSourceAction(groupId: number, source: 'business' | 'realty', selector: string | null): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'groups.sync.update');
  if (!isId(groupId)) return INVALID;
  try {
    const pick = (g: GroupSummary | null) => g?.syncSources.find((s) => s.source === source)?.selector ?? null;
    const before = pick(await getGroup(groupId));
    await setGroupSyncSource(groupId, source, selector, async (trx) => {
      const after = pick(await getGroup(groupId, trx));
      await auditMutation(viewer, {
        action: 'group.source.update', path: '/admin/groups/sync-source', targetType: 'group', targetId: groupId,
        before: { source, selector: before }, after: { source, selector: after },
      }, trx);
    });
    revalidatePath(`/admin/groups/${groupId}`);
    revalidatePath('/admin/groups');
    return { ok: true };
  } catch (e) {
    return failure(e);
  }
}

export async function addGroupMemberAction(groupId: number, identifier: string): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'groups.members.update');
  if (!isId(groupId)) return INVALID;
  try {
    const uuid = await resolvePlayerUuid(identifier);
    if (!uuid) return { ok: false, error: `No player found for "${identifier}".` };
    const was = await isManualMember(groupId, uuid);
    await addManualMember(groupId, uuid, viewer.minecraftUuid, (trx) => auditMutation(viewer, {
      action: 'group.member.add', path: '/admin/groups/member-add', targetType: 'group', targetId: groupId,
      before: { player: uuid, manualMember: was }, after: { player: uuid, manualMember: true },
    }, trx));
    revalidatePath(`/admin/groups/${groupId}`);
    return { ok: true };
  } catch (e) {
    return failure(e);
  }
}

export async function removeGroupMemberAction(groupId: number, playerUuid: string): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'groups.members.update');
  if (!isId(groupId) || !isUuid(playerUuid)) return INVALID;
  try {
    const was = await isManualMember(groupId, playerUuid);
    await removeManualMember(groupId, playerUuid, (trx) => auditMutation(viewer, {
      action: 'group.member.remove', path: '/admin/groups/member-remove', targetType: 'group', targetId: groupId,
      before: { player: playerUuid, manualMember: was }, after: { player: playerUuid, manualMember: false },
    }, trx));
    revalidatePath(`/admin/groups/${groupId}`);
    return { ok: true };
  } catch (e) {
    return failure(e);
  }
}

// ---- API keys and issuer limits -------------------------------------------

function keySnapshot(k: Awaited<ReturnType<typeof findAdminApiKey>>) {
  return k && { revoked: k.revoked === 1, expiresAt: k.expires_at?.toISOString() ?? null, owner: k.owner_uuid, type: k.key_type };
}

export async function revokeApiKeyAction(keyId: number): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'api_keys.revoke');
  if (!isId(keyId)) return INVALID;
  try {
    const before = keySnapshot(await findAdminApiKey(keyId));
    // ADT-14: route through the REST admin API (kysely stays read-only).
    await revokeApiKey(keyId);
    const note = await auditMutation(viewer, {
      action: 'api_key.revoke', path: '/admin/api-keys/revoke', targetType: 'api_key', targetId: keyId,
      before, after: await readAfter(async () => keySnapshot(await findAdminApiKey(keyId))),
    });
    revalidatePath('/admin/api-keys');
    return { ok: true, ...withNote(note) };
  } catch (e) {
    return failure(e);
  }
}

/**
 * Admin force-rotate via the REST admin API (ADT-14). The REST side
 * (AuthService.adminForceRotate) replaces the jti to invalidate the current
 * token and returns only the new expiry — it never mints/persists a token
 * (ADT-6), so the explorer no longer signs JWTs itself. The owner reissues
 * the new token in-game.
 */
export async function rotateApiKeyAction(keyId: number): Promise<{ ok: boolean; expiresAt?: string; error?: string; note?: string }> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'api_keys.rotate');
  if (!isId(keyId)) return INVALID;
  try {
    const before = keySnapshot(await findAdminApiKey(keyId));
    const { expiresAt } = await rotateApiKey(keyId);
    const note = await auditMutation(viewer, {
      action: 'api_key.rotate', path: '/admin/api-keys/rotate', targetType: 'api_key', targetId: keyId,
      before, after: before && { ...before, expiresAt, tokenReplaced: true },
    });
    revalidatePath('/admin/api-keys');
    return { ok: true, expiresAt, ...withNote(note) };
  } catch (e) {
    return { ok: false, error: actionError(e) };
  }
}

/**
 * Set or clear a per-issuer rate-limit multiplier. multiplier = 1 with empty
 * note clears the row (returns to default); otherwise upserts. Clamped to
 * 0.10..1000, mirroring AdminApiKeyController.setRateLimit.
 */
export async function setRateLimitAction(args: {
  ownerUuid: string;
  multiplier: number;
  note: string | null;
}): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'rate_limits.update');
  if (!isUuid(args.ownerUuid) || typeof args.multiplier !== 'number' || !Number.isFinite(args.multiplier)) return INVALID;
  try {
    const mult = clamp(args.multiplier, 0.1, 1000);
    const note = args.note?.trim() || null;
    const before = (await findRateLimitOverride(args.ownerUuid)) ?? { multiplier: '1.00', note: null };
    // Route the write through the REST admin API (ADT-14) — kysely stays read-only.
    const cleared = mult === 1 && !note;
    if (cleared) {
      await clearRateLimitOverride(args.ownerUuid);
    } else {
      await setRateLimitOverride(args.ownerUuid, mult.toFixed(2), note);
    }
    const auditNote = await auditMutation(viewer, {
      action: 'rate_limit.update', path: '/admin/api-keys/rate-limit', targetType: 'player', targetId: args.ownerUuid,
      before, after: cleared ? { multiplier: '1.00', note: null } : { multiplier: mult.toFixed(2), note },
    });
    revalidatePath('/admin/api-keys');
    return { ok: true, ...withNote(auditNote) };
  } catch (e) {
    return failure(e);
  }
}

function clamp(v: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, v));
}

export async function updateGroupMetadataAction(groupId: number, input: unknown): Promise<ActionResult> {
  const viewer = await requireLinkedViewer();
  requirePermission(viewer, 'groups.update');
  if (!isId(groupId)) return INVALID;
  try {
    const before = groupSnapshot(await getGroup(groupId));
    await updateGroupMetadata(groupId, input, async (trx) => {
      await auditMutation(viewer, {
        action: 'group.update', path: `/admin/groups/${groupId}`, targetType: 'group', targetId: groupId,
        before, after: groupSnapshot(await getGroup(groupId, trx)),
      }, trx);
    });
    revalidatePath('/admin/groups');
    revalidatePath(`/admin/groups/${groupId}`);
    return { ok: true };
  } catch (e) { return failure(e); }
}
