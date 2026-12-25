import Link from 'next/link';
import type { ClashAction } from '@/lib/names/clashes';

/**
 * The Fix cell of a row with no firm to rename or release (PAR-501). A "Link
 * player to account" row is fixed with a redirect, which is made in the account
 * redirects tool, so the cell is the way there: while the player is not linked
 * yet, and for a viewer who may open that tool. Every other row has nothing to
 * do from this page.
 */
export function LinkFix({ action, linked, canOpenRedirects }: { action: ClashAction; linked: boolean | null; canOpenRedirects: boolean }) {
  if (action === 'link-identity' && linked !== true && canOpenRedirects) {
    return <Link href="/admin/account-redirects" prefetch={false}>Add a redirect</Link>;
  }
  return <span className="dt-sub">Not fixable here yet</span>;
}
