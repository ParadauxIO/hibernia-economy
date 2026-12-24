import Link from 'next/link';

/**
 * The Fix cell of a "Link player to account" row (PAR-501). The player is linked
 * with a redirect, which is made in the account redirects tool, so the cell is the
 * way there: for a player that is not linked yet, and for a viewer who may open
 * that tool. Every other case has nothing to do from this page.
 */
export function LinkFix({ linked, canOpenRedirects }: { linked: boolean; canOpenRedirects: boolean }) {
  if (!linked && canOpenRedirects) return <Link href="/admin/account-redirects" prefetch={false}>Add a redirect</Link>;
  return <span className="dt-sub">Not fixable here yet</span>;
}
