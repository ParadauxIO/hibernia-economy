// ADT-290: the scripts that drop, truncate or migrate a database refuse a target
// that is not a scratch database on this machine. Run: node --test ops/integration/disposable-db.test.mjs
// The SQL-guard cases need a MariaDB server: set GUARD_TEST_DB_PORT (and optionally
// GUARD_TEST_DB_PASSWORD) to a server whose root user may create databases.
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '../..');
const lib = path.join(here, 'disposable-db.sh');

/** Runs `require_disposable_db host name` in bash and returns the result. */
function guard(host, name) {
  const script = `. ${JSON.stringify(lib)}; require_disposable_db "$1" "$2"`;
  return spawnSync('bash', ['-c', script, 'guard', host, name], { encoding: 'utf8' });
}

test('accepts a scratch database on this machine', () => {
  for (const [host, name] of [
    ['127.0.0.1', 'economy_it'],
    ['localhost', 'economy_test'],
    ['::1', 'it_run_7'],
    ['127.0.0.1', 'economy_upgrade_dirty'],
    ['127.0.0.1', 'economy_scratch'],
  ]) {
    assert.equal(guard(host, name).status, 0, `${host} ${name}`);
  }
});

test('refuses the production-style name', () => {
  const r = guard('127.0.0.1', 'economy');
  assert.equal(r.status, 1);
  assert.match(r.stderr, /does not look disposable/);
});

test('refuses a remote host even with a scratch name', () => {
  for (const host of ['db.example.net', '10.0.0.5', '127.0.0.1.evil.example', '']) {
    const r = guard(host, 'economy_it');
    assert.equal(r.status, 1, host);
    assert.match(r.stderr, /not loopback/);
  }
});

test('refuses names that only look similar, and an empty name', () => {
  for (const name of ['', 'economy_item', 'latest', 'economy-it', 'economy_it; DROP DATABASE x', 'Economy_IT', 'contest']) {
    assert.equal(guard('127.0.0.1', name).status, 1, JSON.stringify(name));
  }
});

/** A directory whose `java` reports a new enough version, so run.sh reaches the guard. */
function withFakeJava() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'fake-java-'));
  const java = path.join(dir, 'java');
  fs.writeFileSync(java, '#!/bin/sh\necho "    java.specification.version = 25" >&2\n');
  fs.chmodSync(java, 0o755);
  return dir;
}

test('run.sh refuses a non-disposable IT_DB_NAME before doing any work', () => {
  const bin = withFakeJava();
  try {
    const env = { ...process.env, PATH: `${bin}:${process.env.PATH}`, IT_DB_EXTERNAL: '1', IT_DB_NAME: 'economy' };
    delete env.JAVA_HOME;
    const r = spawnSync('bash', [path.join(here, 'run.sh')], { encoding: 'utf8', env, timeout: 30000 });
    assert.equal(r.status, 2, r.stderr);
    assert.match(r.stderr, /Refusing to drop and recreate a database/);
  } finally {
    fs.rmSync(bin, { recursive: true, force: true });
  }
});

test('run.sh refuses a remote IT_DB_HOST', () => {
  const bin = withFakeJava();
  try {
    const env = { ...process.env, PATH: `${bin}:${process.env.PATH}`, IT_DB_EXTERNAL: '1', IT_DB_HOST: 'db.example.net', IT_DB_NAME: 'economy_it' };
    delete env.JAVA_HOME;
    const r = spawnSync('bash', [path.join(here, 'run.sh')], { encoding: 'utf8', env, timeout: 30000 });
    assert.equal(r.status, 2, r.stderr);
    assert.match(r.stderr, /not loopback/);
  } finally {
    fs.rmSync(bin, { recursive: true, force: true });
  }
});

test('upgrade-test.sh refuses the Explorer-style DB_NAME and a remote host', () => {
  const script = path.join(root, 'economy-flyway/scripts/upgrade-test.sh');
  for (const extra of [{ DB_NAME: 'economy' }, { DB_HOST: 'db.example.net', DB_NAME: 'economy_upgrade' }]) {
    const r = spawnSync('bash', [script, 'HEAD'], {
      encoding: 'utf8',
      env: { ...process.env, DB_PASSWORD: 'x', ...extra },
      timeout: 30000,
    });
    assert.equal(r.status, 2, r.stderr);
    assert.match(r.stderr, /Refusing to drop and recreate a database/);
  }
});

// --- SQL guards -------------------------------------------------------------
const port = process.env.GUARD_TEST_DB_PORT;
const client = ['mariadb', 'mysql'].find((c) => spawnSync('sh', ['-c', `command -v ${c}`]).status === 0)
  ?? (fs.existsSync(`${os.homedir()}/.local/mariadb/bin/mariadb`) ? `${os.homedir()}/.local/mariadb/bin/mariadb` : null);
const skipSql = !port || !client ? 'set GUARD_TEST_DB_PORT and install a mariadb client' : false;

function mariadb(args, input) {
  return spawnSync(client, ['--no-defaults', '--protocol=tcp', '-h127.0.0.1', `-P${port}`, '-uroot', ...args], {
    encoding: 'utf8',
    input,
    cwd: root,
    env: { ...process.env, MYSQL_PWD: process.env.GUARD_TEST_DB_PASSWORD ?? '' },
  });
}

test('SQL guards stop unless @confirm_db names the connected database', { skip: skipSql }, () => {
  const db = 'adt290_guard_test';
  const run = (file, confirm) =>
    mariadb(
      [`--database=${db}`, ...(confirm ? [`--init-command=SET @confirm_db='${confirm}'`] : [])],
      fs.readFileSync(path.join(root, file), 'utf8'),
    );
  try {
    assert.equal(mariadb([], `DROP DATABASE IF EXISTS ${db}; CREATE DATABASE ${db};`).status, 0);
    for (const file of ['ops/backfill-firm-account-owners.sql', 'ops/system-wallet-routing/prepare-v42.sql']) {
      for (const confirm of [undefined, 'economy']) {
        const refused = run(file, confirm);
        assert.notEqual(refused.status, 0, `${file} confirm=${confirm}`);
        assert.match(refused.stderr, /Subquery returns more than 1 row/);
        // Stopped at the guard: nothing after it ran, so no missing-table error.
        assert.doesNotMatch(refused.stderr, /doesn't exist/);
      }
      // With the right name the guard passes; the empty schema then fails the
      // script's first real statement, which proves it got past the guard.
      const ok = run(file, db);
      assert.doesNotMatch(ok.stderr, /Subquery returns more than 1 row/, file);
      assert.match(ok.stderr, /doesn't exist|ERROR/, file);
    }
  } finally {
    mariadb([], `DROP DATABASE IF EXISTS ${db};`);
  }
});
