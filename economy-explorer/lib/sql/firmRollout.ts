import 'server-only';
import { sql } from 'kysely';
import { db } from '@/lib/db';

// Explorer can deploy before Treasury runs Flyway. V60 has only the flag table.
export async function firmRollout() {
  const { rows } = await sql<{ name: string }>`
    SELECT name FROM feature_flags WHERE enabled=1
      AND name IN ('business.permissions.enabled','business.role_edits')
  `.execute(db);
  const enabled = rows.some(row => row.name === 'business.permissions.enabled');
  return { enabled, edits: enabled && rows.some(row => row.name === 'business.role_edits') };
}

export async function activePermissionRows() {
  return (await firmRollout()).enabled
    ? sql`firm_active_permission`
    : sql`(SELECT role_id, permission FROM firm_role_permission WHERE deleted_at IS NULL)`;
}
