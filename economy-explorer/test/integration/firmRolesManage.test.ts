import { readFileSync } from 'node:fs';
import { beforeAll, describe, expect, it, vi } from 'vitest';
import mysql from 'mysql2/promise';
import { sql } from 'kysely';

vi.hoisted(() => {
  process.env.DB_NAME = `${process.env.DB_NAME ?? 'economy_test'}_rolesmanage`;
});

import { HAS_DB, migrationFiles, resetDbThroughVersion, testDbOptions } from './db';
import { db } from '@/lib/db';
import { firmRolesManageSeeded } from '@/lib/sql/role';

const V75 = () => readFileSync(migrationFiles().find((f) => /V75__/.test(f))!, 'utf8');

async function holders(permission: string): Promise<string[]> {
  const r = await sql<{ role_key: string }>`
    SELECT role_key FROM explorer_role_permission WHERE permission = ${permission} ORDER BY role_key
  `.execute(db);
  return r.rows.map((row) => row.role_key);
}

describe.runIf(HAS_DB)('V75 firm.roles.manage', () => {
  beforeAll(async () => {
    const { database, ...server } = testDbOptions();
    const admin = await mysql.createConnection(server);
    try { await admin.query(`CREATE DATABASE IF NOT EXISTS \`${database}\``); }
    finally { await admin.end(); }
    await resetDbThroughVersion(74);
  });

  it('grants the permission to exactly the roles that hold firm.read, and is safe to run twice', async () => {
    await sql`INSERT INTO explorer_role_definition (role_key, name) VALUES ('custom-reader', 'Reader'), ('custom-other', 'Other')`.execute(db);
    await sql`INSERT INTO explorer_role_permission (role_key, permission) VALUES ('custom-reader', 'firm.read'), ('custom-other', 'account.read')`.execute(db);
    const before = await holders('firm.read');
    expect(await holders('firm.roles.manage')).toEqual([]);

    const conn = await mysql.createConnection(testDbOptions());
    try {
      await conn.query(V75());
      expect(await holders('firm.roles.manage')).toEqual(before);
      await conn.query(V75());
      expect(await holders('firm.roles.manage')).toEqual(before);
    } finally { await conn.end(); }
    expect(before).toEqual(expect.arrayContaining(['player', 'admin', 'custom-reader']));
    expect(await holders('firm.roles.manage')).not.toContain('custom-other');
  });

  it('reads the seeded permission row when the schema history cannot be read', async () => {
    // The test database has no flyway_schema_history table; V75 has been applied above.
    expect(await firmRolesManageSeeded()).toBe(true);
    await sql`DELETE FROM explorer_role_permission WHERE permission = 'firm.roles.manage'`.execute(db);
    expect(await firmRolesManageSeeded()).toBe(false);
  });

  it('throws when neither the history nor the permission table can be read', async () => {
    await sql`RENAME TABLE explorer_role_permission TO explorer_role_permission_away`.execute(db);
    try {
      await expect(firmRolesManageSeeded()).rejects.toThrow();
    } finally {
      await sql`RENAME TABLE explorer_role_permission_away TO explorer_role_permission`.execute(db);
    }
  });
});
