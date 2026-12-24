import Link from 'next/link';
import type { ClashAction } from '@/lib/names/clashes';
import { RetireName } from './retire-name';

/** The linked government and player row a name can be retired from. */
export interface RetireTarget {
  key: string;
  name: string;
  accountId: number;
  /** The viewer has account_redirects.manage. */
  mayRetire: boolean;
}

/**
 * The Fix cell of a row with no firm to rename or release (PAR-501). A "Link
 * player to account" row is fixed in two steps: a redirect, made in the account
 * redirects tool, then retiring the player's name. So the cell is the way to the
 * tool while the player is not linked yet, and the Retire player name control once
 * they are. Every other row has nothing to do from this page.
 */
export function LinkFix({ action, linked, canOpenRedirects, retire, notConfigured }: {
  action: ClashAction;
  linked: boolean | null;
  canOpenRedirects: boolean;
  retire?: RetireTarget | undefined;
  /** Why nothing can be changed from this Explorer, or null. */
  notConfigured?: string | null | undefined;
}) {
  if (action === 'link-identity' && linked !== true && canOpenRedirects) {
    return <Link href="/admin/account-redirects" prefetch={false}>Add a redirect</Link>;
  }
  if (action === 'link-identity' && linked === true && retire) {
    if (!retire.mayRetire) return <span className="dt-sub">Linked. Retiring the name needs the account_redirects.manage permission.</span>;
    if (notConfigured) return <span className="dt-sub">{notConfigured}</span>;
    return <RetireName rowKey={retire.key} name={retire.name} accountId={retire.accountId} />;
  }
  return <span className="dt-sub">Not fixable here yet</span>;
}
