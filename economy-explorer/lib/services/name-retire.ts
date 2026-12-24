import 'server-only';
import { z } from 'zod';
import type { Viewer } from '@/lib/auth/viewer';
import { requirePermission } from '@/lib/auth/access';
import { auditMutation } from '@/lib/audit';
import { loadNameClashes } from '@/lib/services/names';
import { TreasuryApiError, retirePlayerName, treasuryAdminConfigured } from '@/lib/treasury';

// Retire the player name of a linked government and player pair (PAR-501).
// The player's UUID already redirects to the government account; this takes the
// name away from the player so only the account holds it. The player's row,
// wallet and history stay. The browser sends the row key and what staff typed:
// the player, the account and the name all come from the report loaded here.

type SignedIn = Extract<Viewer, { anon: false }>;

const input = z.object({ key: z.string().min(1).max(200), confirmation: z.string().max(200) });

export interface RetireOutcome {
  /** The name was retired but the audit log could not record it. */
  warning?: string;
}

/** Retires the player name on one row of the clash report. Throws an Error with a message for staff. */
export async function retireLinkedPlayerName(viewer: SignedIn, raw: unknown): Promise<RetireOutcome> {
  requirePermission(viewer, 'firm.admin.read');
  requirePermission(viewer, 'account.admin.read');
  requirePermission(viewer, 'account_redirects.manage');
  const parsed = input.safeParse(raw);
  if (!parsed.success) throw new Error('Invalid request.');
  const { key, confirmation } = parsed.data;

  const { clashes } = await loadNameClashes();
  const row = clashes.find((c) => c.key === key);
  const { player, government } = row ?? {};
  if (!row || row.kind !== 'government-player' || row.action !== 'link-identity' || !player || !government) {
    throw new Error('This name is no longer shared. Refresh the page.');
  }
  if (row.linked !== true) throw new Error('Add a redirect for this player first.');
  if (confirmation.trim() !== player.name) throw new Error('Retype the name exactly.');
  if (!treasuryAdminConfigured()) throw new Error('The Treasury admin API is not configured here, so nothing can be changed.');

  try {
    await retirePlayerName(player.uuid, { expectedAccountId: government.id, expectedName: player.name });
  } catch (e) {
    // The endpoint answers its own 404 with REDIRECT_NOT_FOUND. Any other 404 is the
    // API saying it has no such route: it is older than this page.
    if (e instanceof TreasuryApiError && e.status === 404 && e.code !== 'REDIRECT_NOT_FOUND') {
      throw new Error('The Treasury API is older than this page and cannot retire a name yet. Update the API, then try again.');
    }
    throw e;
  }

  // The name is already retired: an audit failure must not turn into a failure.
  try {
    await auditMutation(viewer, {
      action: 'player.name.retire', path: '/admin/names/retire', targetType: 'player', targetId: player.uuid,
      before: { name: player.name, accountId: government.id }, after: { name: null, accountId: government.id },
    });
  } catch (e) {
    return { warning: `The name was retired but could not be recorded in the audit log: ${e instanceof Error ? e.message : String(e)}` };
  }
  return {};
}
