import { firmRollout } from '@/lib/sql/firmRollout';
import 'server-only';
import { hasFirmFinancialAccess } from '@/lib/sql/firm';
import { grantSources } from '@/lib/firmPermissions';
import { sql } from 'kysely';
import { db, uuidToBin } from '@/lib/db';
import { isId } from '@/lib/util/ids';

export async function hasFirmAction(id: number, player: string, action: string) {
  // MariaDB compares an INT column with text by the number the text starts with,
  // so "5 or anything" would be read as firm 5. Only a real id may be compared.
  if (!isId(id)) return false;
  const mode = await firmRollout();
  if (!mode.enabled) {
    return (action === 'sales.export' || action === 'webhook.manage') && hasFirmFinancialAccess(id, player);
  }
  if (action === 'roles.manage' && !mode.edits) return false;
  const subject = uuidToBin(player);
  const grants = grantSources(action);
  const result = await sql<{ allowed: number }>`
    SELECT EXISTS (SELECT 1 FROM firm f WHERE f.firm_id=${id} AND f.is_archived=0
      AND (f.proprietor_uuid_bin=${subject} OR EXISTS (
        SELECT 1 FROM firm_employee_actions e WHERE e.firm_id=f.firm_id
          AND e.subject_uuid_bin=${subject} AND e.permission IN (${sql.join(grants)})))) AS allowed
  `.execute(db);
  return Number(result.rows[0]?.allowed) === 1;
}

export async function accessSnapshot(id: number, player: string) {
  const mode = await firmRollout();
  if (!mode.enabled) return null;
  return db.transaction().setIsolationLevel('repeatable read').execute(async tx => {
    const subject = uuidToBin(player);
    const { rows: [viewer] } = await sql<{ owner: number; editor: number }>`
      SELECT f.proprietor_uuid_bin=${subject} AS owner,
        EXISTS(SELECT 1 FROM firm_employee_actions e WHERE e.firm_id=f.firm_id
          AND e.subject_uuid_bin=${subject} AND e.permission='roles.manage') AS editor
      FROM firm f WHERE f.firm_id=${id} AND f.is_archived=0
        AND (f.proprietor_uuid_bin=${subject} OR EXISTS(SELECT 1 FROM firm_employee e
          WHERE e.firm_id=f.firm_id AND e.player_uuid_bin=${subject} AND e.left_at IS NULL))
    `.execute(tx);
    if (!viewer) return null;
    const actions = await sql<{ permission: string; area: string; description: string }>`
      SELECT permission, area, description FROM firm_action ORDER BY area, permission
    `.execute(tx);
    const roles = await sql<{ name: string; rank_order: number; grants: string | null; employees: string | null }>`
      SELECT r.name, r.rank_order,
        (SELECT GROUP_CONCAT(g.permission ORDER BY g.permission) FROM firm_role_grants g WHERE g.role_id=r.role_id) AS grants,
        (SELECT GROUP_CONCAT(COALESCE(p.current_name,bin_to_uuid(e.player_uuid_bin)) ORDER BY p.current_name)
          FROM firm_employee e LEFT JOIN economy_players p ON p.player_uuid_bin=e.player_uuid_bin
          WHERE e.firm_id=r.firm_id AND e.role_id=r.role_id AND e.left_at IS NULL) AS employees
      FROM firm_role r WHERE r.firm_id=${id} AND r.deleted_at IS NULL ORDER BY r.rank_order
    `.execute(tx);
    const canEdit = mode.edits && !!(viewer.owner || viewer.editor);
    const history = canEdit ? (await sql<{ id: number; actor: string; details: string; changed_at: Date; operation: string }>`
      SELECT h.id, COALESCE(p.current_name,bin_to_uuid(h.actor)) AS actor,h.details,h.changed_at,h.operation
      FROM firm_access_history h LEFT JOIN economy_players p ON p.player_uuid_bin=h.actor
      WHERE h.firm_id=${id} ORDER BY h.id DESC LIMIT 30
    `.execute(tx)).rows : [];
    return { canEdit, actions: actions.rows, roles: roles.rows, revision: Number(history[0]?.id ?? 0), history };
  });
}
