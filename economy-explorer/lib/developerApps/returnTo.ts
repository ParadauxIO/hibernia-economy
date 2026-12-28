/**
 * Where the browser goes after a decision: the returnUrl REST answered with, and
 * nothing else, carrying `status` and, when a grant was made, `grant_id`. Null
 * when there is none or it is not a web address.
 */
export function returnLocation(returnUrl: unknown, status: 'approved' | 'pending' | 'declined', grantId?: string): string | null {
  if (typeof returnUrl !== 'string' || !returnUrl) return null;
  let url: URL;
  try {
    url = new URL(returnUrl);
  } catch {
    return null;
  }
  if (url.protocol !== 'https:' && url.protocol !== 'http:') return null;
  url.searchParams.set('status', status);
  if (grantId) url.searchParams.set('grant_id', grantId);
  else url.searchParams.delete('grant_id');
  return url.toString();
}
