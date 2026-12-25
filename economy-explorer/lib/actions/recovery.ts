'use server';
import { recoveryErrors } from '@/lib/auth/recoveryErrors';
import { createHash, randomBytes, randomInt } from 'node:crypto';
import { cookies, headers } from 'next/headers';
import { waitForRedisReady } from '@/lib/redis';
import { checkAccountRateLimit } from '@/lib/requestRateLimit';
import { createRequestBlocker } from '@/lib/requestBlocking';
import { startRecovery, recoveryStatus, claimRecovery } from '@/lib/sql/recovery';
import { recoveryKeycloakConfig, replaceRecoveredPassword } from '@/lib/auth/recoveryKeycloak';

const COOKIE = 'explorer-recovery';
const ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';
const hash = (value: string) => createHash('sha256').update(value).digest('hex');
const validSecret = (value: string | undefined): value is string => !!value && /^[a-f0-9]{64}$/.test(value);
export type RecoveryResult = {
  state: 'pending' | 'approved' | 'expired' | 'complete' | 'error';
  code?: string;
  username?: string;
  error?: string;
};

const LIMITS = {
  // Ceiling shared by every visitor starting recovery; bounds the total.
  startShared: '60',
  // Per trusted client address, only when the ingress address is trusted.
  startPerAddress: '5',
  // Per recovery cookie: the cookie is 256-bit and identifies one browser.
  status: '30',
  finish: '5',
  // Ceiling over all cookies, so arbitrary well-formed cookies cannot drive unbounded lookups.
  cookieShared: '600',
};

async function limit(key: string, max: string) {
  const limited = await checkAccountRateLimit(key, { limit: max });
  if (limited) throw new Error(limited.status === 429 ? 'Too many attempts. Wait a minute and try again.' : 'Recovery is temporarily unavailable.');
}
/** Start has no cookie yet: a per-address limit when the ingress address is
 * trusted (never X-Forwarded-For), plus a larger ceiling shared by everyone. */
async function guardStart() {
  recoveryKeycloakConfig();
  const ip = createRequestBlocker(process.env)(await headers()).ip;
  await waitForRedisReady();
  if (ip) await limit(`recovery:start:ip:${ip}`, LIMITS.startPerAddress);
  await limit('recovery:start:shared', LIMITS.startShared);
}
/** Status and finish are keyed on the hash of the caller's recovery cookie, so
 * one visitor cannot spend another visitor's budget. */
async function guardCookie(operation: 'status' | 'finish', secret: string) {
  recoveryKeycloakConfig();
  await waitForRedisReady();
  await limit(`recovery:${operation}:${hash(secret)}`, LIMITS[operation]);
  await limit(`recovery:${operation}:shared`, LIMITS.cookieShared);
}
function failure(error: unknown): RecoveryResult {
  // Only controlled messages leave this boundary; SQL and upstream details stay private.
  const message = error instanceof Error && [
    'Too many attempts. Wait a minute and try again.', 'Recovery is temporarily unavailable.',
    'Recovery is unavailable.',
    ...Object.values(recoveryErrors),
  ].includes(error.message) ? error.message : 'Recovery is temporarily unavailable. Please try again later.';
  return { state: 'error', error: message };
}

export async function beginRecovery(): Promise<RecoveryResult> {
  try {
    await guardStart();
    const jar = await cookies();
    const previous = jar.get(COOKIE)?.value;
    const secret = randomBytes(32).toString('hex');
    const code = Array.from({ length: 10 }, () => ALPHABET[randomInt(ALPHABET.length)]).join('');
    await startRecovery(hash(secret), hash(code), validSecret(previous) ? hash(previous) : undefined);
    jar.set(COOKIE, secret, { httpOnly: true, secure: process.env.NODE_ENV === 'production', sameSite: 'strict', path: '/recover', maxAge: 300 });
    return { state: 'pending', code };
  } catch (error) { return failure(error); }
}

export async function checkRecovery(): Promise<RecoveryResult> {
  try {
    const secret = (await cookies()).get(COOKIE)?.value;
    if (!validSecret(secret)) return { state: 'expired' };
    await guardCookie('status', secret);
    return { state: await recoveryStatus(hash(secret)) };
  } catch (error) { return failure(error); }
}

export async function finishRecovery(form: FormData): Promise<RecoveryResult> {
  try {
    const jar = await cookies();
    const secret = jar.get(COOKIE)?.value;
    if (!validSecret(secret)) return { state: 'expired' };
    await guardCookie('finish', secret);
    const password = form.get('password');
    if (typeof password !== 'string' || password.length < 12 || password.length > 128
      || password !== form.get('confirmPassword')) {
      return { state: 'error', error: 'Use 12–128 characters and enter the same password twice.' };
    }
    const subject = await claimRecovery(hash(secret));
    if (!subject) return { state: 'expired' };
    // Remove even when Keycloak fails: a consumed request must never be retried.
    jar.set(COOKIE, '', { httpOnly: true, secure: process.env.NODE_ENV === 'production', sameSite: 'strict', path: '/recover', maxAge: 0 });
    const username = await replaceRecoveredPassword(subject, password);
    return { state: 'complete', username };
  } catch (error) { return failure(error); }
}
