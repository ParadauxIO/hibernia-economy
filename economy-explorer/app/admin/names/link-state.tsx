import Link from 'next/link';

/**
 * What stands beside "Link player to account": whether the player's Minecraft
 * account already redirects to the government account and, when it does not, the
 * way to the tool that adds the redirect for a viewer who may open it (PAR-501).
 */
export function LinkState({ linked, canOpenRedirects }: { linked: boolean; canOpenRedirects: boolean }) {
  if (linked) return <span className="dt-sub"> Already linked</span>;
  return (
    <span className="dt-sub">
      {' Not linked yet'}
      {canOpenRedirects ? <>{'. '}<Link href="/admin/account-redirects" prefetch={false}>Add a redirect</Link></> : null}
    </span>
  );
}
