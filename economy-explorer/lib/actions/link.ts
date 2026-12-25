'use server';
import { randomInt } from 'node:crypto';
import { revalidatePath } from 'next/cache';
import { auth } from '@/lib/auth/authjs';
import { getViewer } from '@/lib/auth/viewer';
import { waitForRedisReady } from '@/lib/redis';
import { checkAccountRateLimit } from '@/lib/requestRateLimit';
import { insertLinkCode, deleteExpiredLinkCodes, deleteLinkCodesForSub } from '@/lib/sql/link';

const ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';
const CODE_LEN = 8;
const TTL_SECONDS = 300;
/** Codes one web login may create per minute. */
const CODES_PER_MINUTE = '5';

export interface LinkStartResult {
  ok: boolean;
  code?: string;
  alreadyLinked?: boolean;
  message?: string;
  error?: string;
}

/** Mirrors LinkController.start (74 LOC Spring controller). */
export async function linkStart(): Promise<LinkStartResult> {
  const viewer = await getViewer();
  if (viewer.anon) return { ok: false, error: 'You must be signed in to generate a link code.' };
  if (viewer.identityUnavailable) return { ok: false, error: 'Link verification unavailable. Try again later.' };
  if (viewer.linked) return { ok: true, alreadyLinked: true, message: 'This account is already linked.' };

  try {
    await waitForRedisReady();
  } catch {
    return { ok: false, error: 'Link codes are temporarily unavailable. Try again later.' };
  }
  const limited = await checkAccountRateLimit(`link-start:${viewer.keycloakSub}`, { limit: CODES_PER_MINUTE });
  if (limited) {
    return {
      ok: false,
      error: limited.status === 429
        ? 'Too many codes requested. Wait a minute and try again.'
        : 'Link codes are temporarily unavailable. Try again later.',
    };
  }

  const webUsername = (await auth())?.username ?? null;
  await deleteExpiredLinkCodes();
  // Only the newest code from a login stays usable.
  await deleteLinkCodesForSub(viewer.keycloakSub);

  for (let attempt = 0; attempt < 5; attempt++) {
    const code = generateCode();
    try {
      await insertLinkCode({
        code,
        sub: viewer.keycloakSub,
        minecraftName: viewer.minecraftName,
        webUsername,
        ttlSeconds: TTL_SECONDS,
      });
      revalidatePath('/link');
      return {
        ok: true,
        code,
        message: `Run /treasuryapi ui link ${code} in-game within 5 minutes, then confirm with /treasuryapi ui link confirm ${code}.`,
      };
    } catch (e) {
      // Astronomically unlikely PK collision — try again.
      if (attempt === 4) {
        console.error('[link] could not store a link code', e);
        return { ok: false, error: 'Failed to generate a code.' };
      }
    }
  }
  return { ok: false, error: 'Failed to generate a code.' };
}

function generateCode(): string {
  // CSPRNG: these codes bind a Keycloak identity to a Minecraft UUID, so they're
  // an auth-adjacent secret — Math.random() is not cryptographically secure.
  let out = '';
  for (let i = 0; i < CODE_LEN; i++) {
    out += ALPHABET[randomInt(ALPHABET.length)];
  }
  return out;
}
