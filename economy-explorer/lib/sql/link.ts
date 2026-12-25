import 'server-only';
import { sql } from 'kysely';
import { db } from '@/lib/db';

/** MariaDB ER_BAD_FIELD_ERROR: the statement names a column that does not exist yet. */
const ER_BAD_FIELD_ERROR = 1054;

function isMissingColumn(e: unknown): boolean {
  for (let cause: unknown = e, depth = 0; cause && depth < 4; depth++) {
    const err = cause as { errno?: unknown; code?: unknown; cause?: unknown };
    if (err.errno === ER_BAD_FIELD_ERROR || err.code === 'ER_BAD_FIELD_ERROR') return true;
    cause = err.cause;
  }
  return false;
}

/**
 * Mirrors treasury-rest-api's ExplorerLinkCodeMapper.insert.
 * Expiry computed DB-side (`NOW() + ttl`) so it always matches the redeem check.
 *
 * `web_username` (V70) is written when the column exists. The Explorer is
 * deployed before the migration runs, so a missing column falls back to the
 * original insert, which keeps code creation working in the meantime (ADT-235).
 */
export async function insertLinkCode(args: {
  code: string;
  sub: string;
  minecraftName: string | null;
  webUsername?: string | null;
  ttlSeconds: number;
}): Promise<void> {
  try {
    await sql`
      INSERT INTO explorer_link_code (code, keycloak_sub, minecraft_name, web_username, expires_at)
      VALUES (${args.code}, ${args.sub}, ${args.minecraftName}, ${args.webUsername ?? null},
              NOW() + INTERVAL ${args.ttlSeconds} SECOND)
    `.execute(db);
  } catch (e) {
    if (!isMissingColumn(e)) throw e;
    await sql`
      INSERT INTO explorer_link_code (code, keycloak_sub, minecraft_name, expires_at)
      VALUES (${args.code}, ${args.sub}, ${args.minecraftName}, NOW() + INTERVAL ${args.ttlSeconds} SECOND)
    `.execute(db);
  }
}

/** Drops expired codes; called opportunistically before each insert. */
export async function deleteExpiredLinkCodes(): Promise<void> {
  await sql`DELETE FROM explorer_link_code WHERE expires_at < NOW()`.execute(db);
}

/** Drops every unused code a web login has issued, so only its newest code works. */
export async function deleteLinkCodesForSub(sub: string): Promise<void> {
  await sql`DELETE FROM explorer_link_code WHERE keycloak_sub = ${sub}`.execute(db);
}
