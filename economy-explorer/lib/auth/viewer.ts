import 'server-only';
import { cache } from 'react';
import { cookies } from 'next/headers';
import { auth } from '@/lib/auth/authjs';
import { resolveAuthorization, permissionsForRoles } from '@/lib/sql/role';
import { findIdentityBySub } from '@/lib/sql/identity';
import { roleFromCapabilities, normalizeCapability } from '@/lib/auth/capabilities';
import type { Permission } from './policy';

export type Viewer =
  | {
      anon: true;
      role: null;
      capabilities: readonly string[];
      permissions: readonly Permission[];
      keycloakSub: null;
      minecraftUuid: null;
      minecraftName: null;
      linked: false;
    }
  | {
      anon: false;
      keycloakSub: string;
      minecraftUuid: string | null;
      minecraftName: string | null;
      linked: boolean;
      identityUnavailable?: boolean;
      role: string;
      capabilities: readonly string[];
      permissions: readonly Permission[];
    };

/** The live player baseline when the role tables answer, else nothing: a narrowed baseline must not widen on a failure. */
async function playerBaseline(): Promise<readonly Permission[]> {
  try {
    return await permissionsForRoles(['player']);
  } catch {
    return [];
  }
}

const ANON: Viewer = {
  anon: true,
  role: null,
  capabilities: [],
  permissions: [],
  keycloakSub: null,
  minecraftUuid: null,
  minecraftName: null,
  linked: false,
};

/**
 * Per-request viewer resolution. Deduped within one RSC render via React `cache()`.
 *
 * Sources:
 * - Auth.js session → keycloak_sub + (optional) minecraft_uuid claim.
 * - explorer_identity → durable sub→player link.
 * - explorer_role     → direct role grants. Absent = 'player'.
 *
 * Anonymous is the public baseline (no session, no role).
 */
// E2E test-auth shim. STRICTLY gated on E2E_TEST_AUTH=1, which is set ONLY in
// the E2E test environment (never in prod images). Lets Playwright assume a
// role via the `e2e_viewer` cookie without standing up Keycloak in CI — the
// only mocked seam; the DB, rendering and all gating logic run for real.
// 'alice' uses the seeded player UUID who owns account #1 (own-data tests).
const E2E_ALICE_UUID = '00000000-0000-0000-0000-00000000a1ce';
async function e2eViewer(): Promise<Viewer | null> {
  const role = (await cookies()).get('e2e_viewer')?.value;
  if (!role || role === 'anon') return null;
  if (normalizeCapability(role)) {
    return {
      anon: false,
      keycloakSub: `e2e-${role}`,
      minecraftUuid: E2E_ALICE_UUID,
      minecraftName: 'Alice',
      linked: true,
      role,
      capabilities: [...new Set(['player', role])],
      permissions: await permissionsForRoles(['player', role]),
    };
  }
  return null;
}

export const getViewer = cache(async (): Promise<Viewer> => {
  if (process.env.E2E_TEST_AUTH === '1') {
    const shim = await e2eViewer();
    if (shim) return shim;
  }

  const session = await auth();
  const sub = session?.keycloakSub;
  if (!session || !sub) return ANON;

  // A signed claim can outlive a repair. Only a confirmed database link grants access.
  let identity;
  try {
    identity = await findIdentityBySub(sub);
  } catch {
    console.warn('[viewer] identity lookup unavailable');
    return {
      anon: false, keycloakSub: sub, minecraftUuid: null, minecraftName: null,
      linked: false, identityUnavailable: true, role: 'player', capabilities: ['player'], permissions: [],
    };
  }
  const viewer = {
    anon: false as const, keycloakSub: sub, minecraftUuid: identity?.playerUuid ?? null,
    minecraftName: identity?.minecraftName ?? null, linked: !!identity,
  };
  try {
    const { roles: capabilities, permissions } = await resolveAuthorization(viewer.minecraftUuid);
    return { ...viewer, role: roleFromCapabilities(capabilities), capabilities, permissions };
  } catch {
    console.warn('[viewer] role resolution unavailable');
    return { ...viewer, role: 'player', capabilities: ['player'], permissions: await playerBaseline() };
  }
});
