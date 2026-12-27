import { itemIconBase } from '@/lib/itemIcon';

/**
 * Content-Security-Policy-Report-Only (ADT-281). The enforced header stays the
 * `frame-ancestors 'none'` entry in next.config.ts; this is the full policy, sent
 * in report-only mode so a browser flags violations without blocking anything.
 * There is no report endpoint in the app, so the policy has no report-uri; the
 * violations show in the browser console.
 */

/** A fresh, unguessable value for one response: 128 bits, base64. */
export function generateNonce(): string {
  return btoa(String.fromCharCode(...crypto.getRandomValues(new Uint8Array(16))));
}

/** The origin of a configured URL, or null when it is unset or not an http(s) URL. */
export function originOf(value: string | undefined | null): string | null {
  const trimmed = value?.trim();
  if (!trimmed) return null;
  try {
    const url = new URL(trimmed);
    return url.protocol === 'https:' || url.protocol === 'http:' ? url.origin : null;
  } catch {
    return null;
  }
}

export interface CspOptions {
  nonce: string;
  env?: Record<string, string | undefined>;
}

/** Builds the policy string for one response. */
export function buildCspReportOnly({ nonce, env = process.env }: CspOptions): string {
  const umami = originOf(env.UMAMI_SCRIPT_URL);
  const faro = originOf(env.FARO_COLLECTOR_URL);
  const icons = itemIconBase(env.ITEM_ICON_BASE).origin;
  const dev = env.NODE_ENV !== 'production';
  const nonceSource = `'nonce-${nonce}'`;
  const directives: Record<string, string[]> = {
    'default-src': ["'self'"],
    'script-src': ["'self'", nonceSource, ...(umami ? [umami] : []), ...(dev ? ["'unsafe-eval'"] : [])],
    // Inline <style> elements carry the nonce. React's style="" attributes (chart
    // geometry, column widths) cannot, so they are allowed on their own.
    'style-src': ["'self'", nonceSource],
    'style-src-attr': ["'unsafe-inline'"],
    'img-src': ["'self'", 'data:', 'blob:', icons],
    'font-src': ["'self'", 'data:'],
    'connect-src': ["'self'", ...(umami ? [umami] : []), ...(faro ? [faro] : [])],
    'object-src': ["'none'"],
    'base-uri': ["'self'"],
    'frame-ancestors': ["'none'"],
  };
  return Object.entries(directives).map(([name, sources]) => `${name} ${sources.join(' ')}`).join('; ');
}
