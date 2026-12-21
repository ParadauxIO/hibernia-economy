import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import mysql from 'mysql2/promise';
import { classify, realmSubjects, reconcile } from './reconcile-identities.mjs';

test('rejects a different realm before requesting a service token or connecting to the database', () => {
  const script = fileURLToPath(new URL('./reconcile-identities.mjs', import.meta.url));
  const result = spawnSync(process.execPath, [script], { encoding: 'utf8', env: {
    AUTH_KEYCLOAK_ISSUER: 'https://id.example/realms/other',
    RECONCILE_REALM_URL: 'https://id.example/realms/expected',
    DB_HOST: 'localhost', DB_NAME: 'example', DB_USERNAME: 'example', DB_PASSWORD: 'unused',
    RECONCILE_CLIENT_ID: 'test', RECONCILE_CLIENT_SECRET: 'unused',
  } });
  assert.equal(result.status, 1);
  assert.equal(result.stderr.trim(), 'Configured issuer does not match the reviewed realm');
});

test('incomplete or overlapping pages cannot authorize a repair', async () => {
  for (const bad of [[], [{ id: 'one' }]]) {
    const pages = [2, [{ id: 'one' }], bad];
    await assert.rejects(realmSubjects(async () => pages.shift()), /Incomplete|overlapping/);
  }
  const pages = [2, [{ id: 'one' }, { id: 'two' }], 3];
  await assert.rejects(realmSubjects(async () => pages.shift()), /changed/);
  assert.throws(() => classify([{ sub: 'local', player: 'p' }], new Set(['other']), 'target'), /No matching/);
});

test('V63 repair preserves proof, holds both conflicting subjects and backs up every row', {
  skip: process.env.RUN_INTEGRATION !== '1',
}, async () => {
  const { DB_HOST: host, DB_NAME: database, DB_USERNAME: user, DB_PASSWORD: password } = process.env;
  assert.match(database, /test/i);
  const schema = 'identity_test_repair_' + process.pid;
  const admin = await mysql.createConnection({ host, user, password, port: Number(process.env.DB_PORT) });
  await admin.query('CREATE DATABASE ??', [schema]);
  const db = await mysql.createConnection({ host, database: schema, user, password, port: Number(process.env.DB_PORT), multipleStatements: true });
  const subjects = new Set(['valid', 'left', 'right']);
  try {
    await db.query(`CREATE TABLE explorer_identity (
      keycloak_sub varchar(64) PRIMARY KEY, player_uuid_bin binary(16), minecraft_name varchar(32),
      linked_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, linked_by varchar(64)) ENGINE=InnoDB;
      CREATE TABLE explorer_link_code (id INT);
      CREATE TABLE explorer_password_recovery (id INT);
      INSERT INTO explorer_link_code VALUES (1);
      INSERT INTO explorer_password_recovery VALUES (1);
      INSERT INTO explorer_identity(keycloak_sub,player_uuid_bin) VALUES
        ('local','A'),('valid','A'),('left','B'),('right','B'),('orphan','C')`);
    const { counts, digest } = await reconcile(db, subjects, database);
    assert.deepEqual(counts, { keep: 1, missing: 2, review: 2, needProof: 1 });
    await assert.rejects(reconcile(db, subjects, 'wrong-target', digest), /Plan changed/);
    await assert.rejects(reconcile(db, new Set([...subjects, 'orphan']), database, digest), /Plan changed/);
    await db.query("CREATE TRIGGER stop_delete BEFORE DELETE ON explorer_identity FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='simulated write failure'");
    await assert.rejects(reconcile(db, subjects, database, digest), /simulated write failure/);
    const [[original]] = await db.query('SELECT COUNT(*) n FROM explorer_identity');
    assert.equal(original.n, 5);
    for (const table of ['explorer_identity_review', 'explorer_identity_backup_v63']) {
      const [[empty]] = await db.query('SELECT COUNT(*) n FROM ??', [table]);
      assert.equal(empty.n, 0);
    }
    await db.query('DROP TRIGGER stop_delete; DROP TABLE explorer_identity_review, explorer_identity_backup_v63');
    await reconcile(db, subjects, database, digest);
    await db.query(await readFile(new URL('../../economy-flyway/src/main/resources/db/migration/V64__unique_explorer_identity.sql', import.meta.url), 'utf8'));
    const [rows] = await db.query('SELECT keycloak_sub FROM explorer_identity');
    assert.deepEqual(rows, [{ keycloak_sub: 'valid' }]);
    for (const [table, n] of [['explorer_identity_backup_v63', 5], ['explorer_identity_review', 2],
      ['explorer_link_code', 0], ['explorer_password_recovery', 0]]) {
      const [[row]] = await db.query('SELECT COUNT(*) n FROM ??', [table]);
      assert.equal(row.n, n);
    }
    await assert.rejects(db.query("INSERT INTO explorer_identity(keycloak_sub,player_uuid_bin) VALUES ('other','A')"), { code: 'ER_DUP_ENTRY' });
    await db.query("INSERT INTO explorer_identity(keycloak_sub,player_uuid_bin) VALUES ('proved','C')");
  } finally {
    await db.end();
    await admin.query('DROP DATABASE ??', [schema]);
    await admin.end();
  }
});
