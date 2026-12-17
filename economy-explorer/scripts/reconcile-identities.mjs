// One-time, offline preflight for V64. Never import this into the web process.
import { createHash } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import mysql from 'mysql2/promise';

export async function realmSubjects(read) {
  const count = await read('/users/count');
  if (!Number.isSafeInteger(count) || count < 1) throw Error('Empty or invalid realm inventory');
  const ids = new Set();
  while (ids.size < count) {
    const page = await read('/users?briefRepresentation=true&max=100&first=' + ids.size);
    if (!Array.isArray(page) || !page.length) throw Error('Incomplete realm inventory');
    for (const user of page) {
      if (!user.id || typeof user.id !== 'string' || ids.has(user.id)) throw Error('Invalid or overlapping realm pages');
      ids.add(user.id);
    }
  }
  if (ids.size !== count || await read('/users/count') !== count) throw Error('Realm inventory changed');
  return ids;
}

async function inventory(issuer) {
  const url = new URL(issuer);
  if (url.protocol !== 'https:' || url.username || url.password || url.search || url.hash
      || !/\/realms\/[\w.-]+$/.test(url.pathname)) throw Error('Invalid issuer');
  const admin = issuer.replace(/\/realms\/([^/]+)$/, '/admin/realms/$1');
  async function json(endpoint, options) {
    const res = await fetch(endpoint, { ...options, redirect: 'error', signal: AbortSignal.timeout(15000) });
    if (!res.ok) throw Error('Keycloak request failed, HTTP ' + res.status);
    return res.json();
  }
  const token = await json(issuer + '/protocol/openid-connect/token', {
    method: 'POST', body: new URLSearchParams({
      grant_type: 'client_credentials', client_id: process.env.RECONCILE_CLIENT_ID,
      client_secret: process.env.RECONCILE_CLIENT_SECRET,
    }),
  });
  if (!token.access_token) throw Error('Missing service token');
  return realmSubjects(path => json(admin + path, { headers: { Authorization: 'Bearer ' + token.access_token } }));
}

export function classify(rows, subjects, target) {
  const live = new Map();
  for (const { sub, player } of rows) {
    if (subjects.has(sub)) live.set(player, (live.get(player) ?? 0) + 1);
  }
  if (rows.length && !live.size) throw Error('No matching subjects. Verify issuer and database');
  const plan = rows.map(row => ({ ...row, status: !subjects.has(row.sub) ? 'missing'
    : live.get(row.player) > 1 ? 'review' : 'keep' }));
  const counts = { keep: 0, review: 0, missing: 0, needProof: new Set(rows.filter(r => !live.has(r.player)).map(r => r.player)).size };
  for (const row of plan) counts[row.status]++;
  return { plan, counts, digest: createHash('sha256').update(JSON.stringify([target, plan])).digest('hex') };
}

export async function reconcile(db, subjects, target, approved) {
  const select = 'SELECT keycloak_sub sub, HEX(player_uuid_bin) player, minecraft_name, UNIX_TIMESTAMP(linked_at) linked, linked_by FROM explorer_identity ORDER BY keycloak_sub';
  const [rows] = await db.query(select);
  const { counts, digest, plan } = classify(rows, subjects, target);
  if (!approved) return { counts, digest };
  if (approved !== digest) throw Error('Plan changed. Run a fresh dry run');
  // Never reuse a previous backup. DDL commits implicitly, so create empty
  // structures first and copy/hold/remove together in one InnoDB transaction.
  await db.query('CREATE TABLE explorer_identity_backup_v63 LIKE explorer_identity');
  await db.query('CREATE TABLE explorer_identity_review LIKE explorer_identity');
  await db.query('SET TRANSACTION ISOLATION LEVEL SERIALIZABLE');
  await db.beginTransaction();
  try {
    const [locked] = await db.query(select + ' FOR UPDATE');
    if (classify(locked, subjects, target).digest !== digest) throw Error('Links changed during reconciliation');
    const [backup] = await db.query('INSERT INTO explorer_identity_backup_v63 SELECT * FROM explorer_identity');
    if (backup.affectedRows !== rows.length) throw Error('Backup mismatch');
    for (const { sub, status } of plan) {
      if (status === 'keep') continue;
      if (status === 'review') {
        const [held] = await db.execute('INSERT INTO explorer_identity_review SELECT * FROM explorer_identity WHERE keycloak_sub=?', [sub]);
        if (held.affectedRows !== 1) throw Error('Review mismatch');
      }
      const [removed] = await db.execute('DELETE FROM explorer_identity WHERE keycloak_sub=?', [sub]);
      if (removed.affectedRows !== 1) throw Error('Unexpected row count');
    }
    const [remaining] = await db.query(select);
    if (remaining.length !== counts.keep || new Set(remaining.map(r => r.player)).size !== counts.keep
        || remaining.some(r => !subjects.has(r.sub))) throw Error('Invalid final identity set');
    await db.commit();
    return { counts, digest, applied: true };
  } catch (error) {
    await db.rollback();
    throw error;
  }
}

async function main() {
  const args = process.argv.slice(2);
  if (args.length && (args.length !== 2 || args[0] !== '--apply' || !/^[a-f0-9]{64}$/.test(args[1]))) {
    throw Error('Expected no arguments or --apply <reviewed digest>');
  }
  const keys = ['AUTH_KEYCLOAK_ISSUER', 'RECONCILE_REALM_URL', 'DB_HOST', 'DB_NAME', 'DB_USERNAME', 'DB_PASSWORD',
    'RECONCILE_CLIENT_ID', 'RECONCILE_CLIENT_SECRET'];
  if (args.length) keys.push('RECONCILE_EXPECTED_USERS');
  for (const key of keys) {
    if (!process.env[key]) throw Error('Missing ' + key);
  }
  // Bind approval to the destination and link decisions only. Credentials may rotate between runs.
  const issuer = process.env.AUTH_KEYCLOAK_ISSUER.replace(/\/$/, '');
  const expectedRealm = process.env.RECONCILE_REALM_URL.replace(/\/$/, '');
  if (issuer !== expectedRealm) throw Error('Configured issuer does not match the reviewed realm');
  const host = process.env.DB_HOST, database = process.env.DB_NAME, port = Number(process.env.DB_PORT || 3306);
  const subjects = await inventory(issuer);
  console.log({ realmUsers: subjects.size });
  if (args.length && Number(process.env.RECONCILE_EXPECTED_USERS) !== subjects.size) {
    throw Error('Inventory does not match the independently verified realm count');
  }
  const db = await mysql.createConnection({ host, database, port, user: process.env.DB_USERNAME, password: process.env.DB_PASSWORD });
  try {
    console.log(await reconcile(db, subjects, [expectedRealm, host, port, database], args[1]));
  } finally { await db.end(); }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch(error => {
    console.error(error.code ? 'Reconciliation failed: ' + error.code : error.message);
    process.exitCode = 1;
  });
}
