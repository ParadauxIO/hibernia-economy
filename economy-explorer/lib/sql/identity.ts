import 'server-only';
import { db, binToUuid } from '@/lib/db';

export interface ExplorerIdentity {
  keycloakSub: string;
  playerUuid: string;
  minecraftName: string | null;
  linkedAt: Date;
  linkedBy: string | null;
}

/** Mirrors treasury-rest-api's ExplorerIdentityMapper.findBySub. */
export async function findIdentityBySub(sub: string): Promise<ExplorerIdentity | null> {
  const row = await db
    .selectFrom('explorer_identity')
    .selectAll()
    .where('keycloak_sub', '=', sub)
    .executeTakeFirst();
  if (!row) return null;
  return {
    keycloakSub: row.keycloak_sub,
    playerUuid: binToUuid(row.player_uuid_bin),
    minecraftName: row.minecraft_name,
    linkedAt: row.linked_at,
    linkedBy: row.linked_by,
  };
}
