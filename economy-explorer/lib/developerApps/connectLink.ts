// A customer link is /connect/{appId}?link={token}. proxy.ts moves the token out
// of the address into an HttpOnly cookie straight away, so it never reaches the
// access log, analytics, a Referer header or the sign-in provider. The page then
// runs at /connect/{appId}?customer=1, which is what survives signing in.
// Edge-safe: no imports.

export const LINK_PARAM = 'link';
export const CUSTOMER_PARAM = 'customer';
export const LINK_COOKIE_MAX_AGE = 60 * 60 * 24;

export const linkCookieName = (appId: string) => `app_link_${appId.toLowerCase()}`;

export type CustomerLink = { state: 'open'; customerRef: string } | { state: 'invalid' | 'used' | 'expired' };

export const LINK_PROBLEM = {
  invalid: 'This link is not valid. Get a new link from the app.',
  used: 'This link has already been used. Get a new link from the app.',
  expired: 'This link has expired. Get a new link from the app.',
} as const;

/** A link token as REST may issue one. */
export function isLinkToken(value: unknown): value is string {
  return typeof value === 'string' && /^[A-Za-z0-9._~-]{8,256}$/.test(value);
}

const CONNECT_PATH = /^\/connect\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i;

export function connectAppId(path: string): string | null {
  return CONNECT_PATH.exec(path)?.[1]?.toLowerCase() ?? null;
}
