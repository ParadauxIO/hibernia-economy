/** Longest return path accepted from a `callbackUrl` or login redirect. */
export const MAX_RETURN_PATH_LENGTH = 2048;

/**
 * The same-site path to return to after sign-in or linking, or `/` when the
 * value is not one: it must be a string starting with a single `/`, with no
 * backslash or control character, and shorter than {@link MAX_RETURN_PATH_LENGTH}.
 */
export function safeReturnPath(path: unknown): string {
  if (typeof path !== 'string' || path.length >= MAX_RETURN_PATH_LENGTH) return '/';
  if (!path.startsWith('/') || path.startsWith('//')) return '/';
  return /[\\\u0000-\u001f\u007f]/.test(path) ? '/' : path;
}
