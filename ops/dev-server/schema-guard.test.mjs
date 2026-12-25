import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import crypto from 'node:crypto';
import { spawn } from 'node:child_process';
import net from 'node:net';
import { fileURLToPath } from 'node:url';
import { parseGuard, loadGuard, verifyInstalled, approvedBundle, PROVIDERS } from './schema-guard.mjs';
const here = path.dirname(fileURLToPath(import.meta.url));
const fixtureJars = JSON.parse(fs.readFileSync(path.join(here, 'jar-fixtures.json')));
const sha = 'a'.repeat(40), old = 'b'.repeat(40);
function setup() {
  fs.mkdirSync(path.join(process.cwd(), '.context'), { recursive: true });
  const root = fs.mkdtempSync(path.join(process.cwd(), '.context', 'g-'));
  for (const sub of ['plugins', 'dev-deploy/history/' + sha, 'bin']) fs.mkdirSync(path.join(root, sub), { recursive: true });
  const bundle = { sha, jars: [], hashes: {}, providers: {} };
  for (const name of PROVIDERS) {
    const jar = name.toLowerCase() + '-fixture.jar', data = Buffer.from(fixtureJars[name], 'base64');
    fs.writeFileSync(path.join(root, 'dev-deploy/history', sha, jar), data);
    bundle.jars.push(jar); bundle.hashes[jar] = crypto.createHash('sha256').update(data).digest('hex'); bundle.providers[name] = jar;
  }
  const guard = { version: 1, schema: 'system-plugin-key-v42', bundles: [bundle] };
  fs.writeFileSync(path.join(root, 'approval.json'), JSON.stringify(guard));
  fs.writeFileSync(path.join(root, 'dev-deploy/state.json'), JSON.stringify({ paused: true, deployed: { sha: old, jars: ['old.jar'] }, failed: null }));
  fs.writeFileSync(path.join(root, 'bin/gh'), '#!/bin/sh\nexit 1\n', { mode: 0o755 });
  fs.writeFileSync(path.join(root, 'start-local.sh'), '#!/bin/bash\necho started >> starts.log\nif [ -f fail-boot ]; then echo "[00:00:00 INFO]: Error occurred while enabling Treasury vfixture"; fi\necho "[00:00:00 INFO]: Done (0.1s)!"\nwhile read -r line; do [ "$line" = stop ] && exit 0; done\n', { mode: 0o755 });
  return { root, bundle, guard };
}
const delay = (ms) => new Promise((r) => setTimeout(r, ms));
async function start(root, extraEnv = {}) {
  // Model the Infisical launcher boundary with synthetic secrets; no network or local secret files.
  const child = spawn(process.execPath, [path.join(here, 'agent.mjs')], { env: { ...process.env, SERVER_DIR: root, STAGING_SECRET_SCOPE: 'staging', SANDBOX_DB_PASSWORD: 'fixture-only', PATH: path.join(root, 'bin') + ':' + process.env.PATH, POLL_SECONDS: '600', START_TIMEOUT_MINUTES: '0.05', ...extraEnv }, stdio: ['ignore', 'pipe', 'pipe'] });
  child.output = '';
  for (const stream of [child.stdout, child.stderr]) stream.on('data', (d) => { child.output += d; });
  for (let i = 0; i < 100; i++) { if (fs.existsSync(path.join(root, 'dev-deploy/control.sock'))) return child; await delay(10); }
  throw new Error('Fixture controller did not start');
}
async function ctl(root, text) {
  return new Promise((resolve, reject) => { const s = net.createConnection(path.join(root, 'dev-deploy/control.sock')); let out = ''; s.on('connect', () => s.write(text + '\n')); s.on('data', (b) => out += b); s.on('end', () => resolve(out.trim())); s.on('error', reject); });
}
async function stop(child) { if (child.exitCode !== null) return; child.kill('SIGTERM'); await new Promise((r) => child.once('exit', r)); }
function state(root) { return JSON.parse(fs.readFileSync(path.join(root, 'dev-deploy/state.json'))); }

test('missing/malformed marker fails closed and unapproved SHA is rejected', () => {
  const f = setup(); try {
    assert.throws(() => loadGuard(path.join(f.root, 'missing'), true), /missing/);
    assert.throws(() => parseGuard('{}'), /Invalid/);
    assert.throws(() => approvedBundle(f.guard, old), /not approved/);
  } finally { fs.rmSync(f.root, { recursive: true }); }
});
test('partial, tampered and duplicate-provider bundles cannot boot', () => {
  const f = setup(); try {
    const dir = path.join(f.root, 'plugins');
    for (const jar of f.bundle.jars) fs.copyFileSync(path.join(f.root, 'dev-deploy/history', sha, jar), path.join(dir, jar));
    assert.equal(verifyInstalled(f.guard, dir).sha, sha);
    const file = path.join(dir, f.bundle.jars[0]); fs.appendFileSync(file, 'tamper'); assert.throws(() => verifyInstalled(f.guard, dir));
    fs.copyFileSync(path.join(f.root, 'dev-deploy/history', sha, f.bundle.jars[0]), file);
    fs.copyFileSync(file, path.join(dir, 'duplicate-old-provider.jar')); assert.throws(() => verifyInstalled(f.guard, dir));
    fs.unlinkSync(path.join(dir, 'duplicate-old-provider.jar')); fs.unlinkSync(file); assert.throws(() => verifyInstalled(f.guard, dir));
  } finally { fs.rmSync(f.root, { recursive: true }); }
});
test('paused install survives restart; boot/adopt required; resume only approved bundle', async () => {
  const f = setup(); let child;
  try {
    child = await start(f.root);
    assert.match(await ctl(f.root, 'maintenance-arm ' + path.join(f.root, 'approval.json')), /armed/);
    assert.match(await ctl(f.root, 'resume'), /ERROR/); assert.equal(state(f.root).paused, true);
    assert.equal(fs.existsSync(path.join(f.root, 'starts.log')), false);
    assert.match(await ctl(f.root, 'maintenance-install ' + sha), /installed/);
    assert.match(await ctl(f.root, 'resume'), /Adopt/);
    await stop(child); child = await start(f.root);
    assert.equal(fs.existsSync(path.join(f.root, 'starts.log')), false);
    assert.match(await ctl(f.root, 'maintenance-boot ' + sha), /smoke passed/);
    assert.equal(JSON.parse(await ctl(f.root, 'status')).paused, true);
    assert.match(await ctl(f.root, 'maintenance-adopt ' + sha), /adopted/);
    assert.match(await ctl(f.root, 'resume'), /^resumed/);
    assert.equal(state(f.root).deployed.sha, sha); assert.equal(state(f.root).paused, false);
  } finally { if (child) await stop(child); fs.rmSync(f.root, { recursive: true }); }
});
test('failed boot remains paused, preserves candidate, never restores old JARs', async () => {
  const f = setup(); let child;
  try {
    fs.writeFileSync(path.join(f.root, 'fail-boot'), '1'); child = await start(f.root);
    await ctl(f.root, 'maintenance-arm ' + path.join(f.root, 'approval.json'));
    await ctl(f.root, 'maintenance-install ' + sha);
    assert.match(await ctl(f.root, 'maintenance-boot ' + sha), /Boot failed; no rollback/);
    const status = JSON.parse(await ctl(f.root, 'status'));
    assert.equal(status.serverRunning, false); assert.equal(status.paused, true);
    assert.equal(state(f.root).staged.bootVerified, false); assert.equal(verifyInstalled(f.guard, path.join(f.root, 'plugins')).sha, sha);
    await stop(child); child = await start(f.root);
    assert.equal(JSON.parse(await ctl(f.root, 'status')).serverRunning, false);
    assert.match(await ctl(f.root, 'resume'), /Adopt/);
  } finally { if (child) await stop(child); fs.rmSync(f.root, { recursive: true }); }
});

/** What release-metadata.mjs writes for a bundle. */
function manifestFor(bundle) {
  return { version: '2026.12.1.1-dev-g' + sha.slice(0, 12), sha, jars: bundle.jars, sha256: bundle.hashes };
}

function automaticFixture(f) {
  const release = path.join(f.root, 'release-source'); fs.mkdirSync(release);
  for (const jar of f.bundle.jars) fs.copyFileSync(path.join(f.root, 'dev-deploy/history', sha, jar), path.join(release, jar));
  fs.writeFileSync(path.join(release, 'manifest.json'), JSON.stringify(manifestFor(f.bundle)));
  const oldDir = path.join(f.root, 'dev-deploy/history', old); fs.mkdirSync(oldDir);
  const oldJars = [];
  for (const name of PROVIDERS) {
    const jar = 'old-' + name.toLowerCase() + '.jar'; oldJars.push(jar);
    for (const dir of [oldDir, path.join(f.root, 'plugins')]) fs.writeFileSync(path.join(dir, jar), Buffer.from(fixtureJars[name], 'base64'));
  }
  fs.writeFileSync(path.join(f.root, 'dev-deploy/state.json'), JSON.stringify({ paused: false, schemaGuardRequired: true, deployed: { sha: old, jars: oldJars }, failed: null }));
  fs.writeFileSync(path.join(f.root, 'dev-deploy/schema-compatibility.json'), JSON.stringify(f.guard));
  fs.mkdirSync(path.join(f.root, 'dev-deploy/repo/.git'), { recursive: true });
  fs.writeFileSync(path.join(f.root, 'dev-deploy/repo/gradlew'), '#!/bin/sh\n[ "$FLYWAY_PASSWORD" = fixture-only ] || exit 2\n[ -z "$SANDBOX_DB_PASSWORD$STAGING_SECRET_SCOPE" ] || exit 3\n[ -f ../../migration-fail ] && exit 1\nexit 0\n');
  fs.writeFileSync(path.join(f.root, 'bin/git'), '#!/bin/sh\nexit 0\n', { mode: 0o755 });
  fs.writeFileSync(path.join(f.root, 'bin/gh'), `#!${process.execPath}\nconst fs=require('node:fs'),path=require('node:path');const a=process.argv.slice(2);fs.appendFileSync(path.join(process.env.SERVER_DIR,'gh.log'),a.join(' ')+'\\n');const src=path.join(process.env.SERVER_DIR,'release-source');if(a[0]==='release'){if(a.includes('-O'))process.stdout.write(fs.readFileSync(path.join(src,'manifest.json')));else{const dst=a[a.indexOf('-D')+1];for(const n of fs.readdirSync(src))fs.copyFileSync(path.join(src,n),path.join(dst,n));}}else process.stdout.write('{"id":1}');\n`, { mode: 0o755 });
  fs.writeFileSync(path.join(f.root, 'start-local.sh'), '#!/bin/bash\nif [ -n "$DB_ONLY" ]; then echo "Sandbox database is up"; cat >/dev/null; exit 0; fi\necho started >> starts.log\nif [ -f fail-boot ]; then echo "[00:00:00 INFO]: Error occurred while enabling Treasury vfixture"; fi\necho "[00:00:00 INFO]: Done (0.1s)!"\nwhile read -r line; do [ "$line" = stop ] && exit 0; done\n');
}
async function settled(root) {
  for (let i = 0; i < 200; i++) {
    const s = JSON.parse(await ctl(root, 'status'));
    if (!s.busy) return s;
    await delay(10);
  }
  throw new Error('Fixture deploy did not settle');
}
test('automatic startup deployment refuses old rollback and does not restart after pause', async () => {
  const f = setup(); let child;
  try {
    automaticFixture(f); fs.writeFileSync(path.join(f.root, 'fail-boot'), '1');
    child = await start(f.root); const status = await settled(f.root);
    assert.equal(status.paused, true); assert.equal(status.serverRunning, false);
    assert.equal(status.failed, sha); assert.equal(verifyInstalled(f.guard, path.join(f.root, 'plugins')).sha, sha);
    assert.equal(fs.readFileSync(path.join(f.root, 'starts.log'), 'utf8').trim().split('\n').length, 1);
    await stop(child); child = await start(f.root);
    assert.equal(JSON.parse(await ctl(f.root, 'status')).serverRunning, false);
    assert.equal(fs.readFileSync(path.join(f.root, 'starts.log'), 'utf8').trim().split('\n').length, 1);
  } finally { if (child) await stop(child); fs.rmSync(f.root, { recursive: true }); }
});
test('migration failure cannot boot old incompatible installed JARs, including after process restart', async () => {
  const f = setup(); let child;
  try {
    automaticFixture(f); fs.writeFileSync(path.join(f.root, 'migration-fail'), '1');
    child = await start(f.root);
    // The failed migration attempts a start; the schema guard persists pause and may terminate startup.
    for (let i = 0; i < 200 && !state(f.root).paused; i++) await delay(10);
    assert.equal(state(f.root).paused, true); assert.equal(state(f.root).failed, sha);
    assert.equal(fs.existsSync(path.join(f.root, 'starts.log')), false);
    await stop(child); child = await start(f.root);
    assert.equal(JSON.parse(await ctl(f.root, 'status')).serverRunning, false);
    assert.equal(fs.existsSync(path.join(f.root, 'starts.log')), false);
  } finally { if (child) await stop(child); fs.rmSync(f.root, { recursive: true }); }
});

// A manifest the agent must refuse before it touches any file: no guard file, so the
// schema guard is not what stops it.
function rejectedFixture(f, change) {
  automaticFixture(f);
  fs.rmSync(path.join(f.root, 'dev-deploy/schema-compatibility.json'));
  const state = JSON.parse(fs.readFileSync(path.join(f.root, 'dev-deploy/state.json')));
  delete state.schemaGuardRequired;
  fs.writeFileSync(path.join(f.root, 'dev-deploy/state.json'), JSON.stringify(state));
  const manifestFile = path.join(f.root, 'release-source/manifest.json');
  const manifest = change(JSON.parse(fs.readFileSync(manifestFile, 'utf8')));
  fs.writeFileSync(manifestFile, JSON.stringify(manifest));
  fs.mkdirSync(path.join(f.root, 'worlds'));
  fs.writeFileSync(path.join(f.root, 'worlds/level.dat'), 'precious');
  fs.writeFileSync(path.join(f.root, 'dev-deploy/sentinel'), 'precious');
}
const untouched = (f) => {
  assert.equal(fs.readFileSync(path.join(f.root, 'worlds/level.dat'), 'utf8'), 'precious');
  assert.equal(fs.readFileSync(path.join(f.root, 'dev-deploy/sentinel'), 'utf8'), 'precious');
  assert.equal(fs.existsSync(path.join(f.root, 'dev-deploy/history', old)), true);
  assert.equal(fs.readdirSync(path.join(f.root, 'plugins')).every((n) => n.startsWith('old-')), true);
  assert.equal(fs.readdirSync(path.join(f.root, 'dev-deploy/history')).length, 2);
  assert.equal(state(f.root).deployed.sha, old);
};
for (const [name, change, message] of [
  ['a sha that is a path', (m) => ({ ...m, sha: '../..' }), /manifest rejected: Manifest sha/],
  ['a sha with upper-case or short hex', (m) => ({ ...m, sha: 'ABC' }), /manifest rejected: Manifest sha/],
  ['a jar name with a slash', (m) => ({ ...m, jars: [...m.jars.slice(1), '../evil.jar'], sha256: { ...m.sha256, '../evil.jar': 'a'.repeat(64) } }), /manifest rejected: Manifest jar name/],
  ['a jar that is not a .jar', (m) => ({ ...m, jars: [...m.jars.slice(1), 'evil.sh'], sha256: { ...m.sha256, 'evil.sh': 'a'.repeat(64) } }), /manifest rejected: Manifest jar name/],
  ['a missing sha256 map', (m) => ({ ...m, sha256: undefined }), /manifest rejected: Manifest has no sha256/],
  ['a malformed version', (m) => ({ ...m, version: '1.0; rm -rf /' }), /manifest rejected: Manifest version/],
]) {
  test(`manifest with ${name} is rejected before any file is touched`, async () => {
    const f = setup(); let child;
    try {
      rejectedFixture(f, change);
      child = await start(f.root); await settled(f.root);
      assert.match(child.output, message);
      untouched(f);
      assert.equal(fs.existsSync(path.join(f.root, 'gh.log')) && /deployments|-D /.test(fs.readFileSync(path.join(f.root, 'gh.log'), 'utf8')), false);
    } finally { if (child) await stop(child); fs.rmSync(f.root, { recursive: true }); }
  });
}
test('a jar whose bytes differ from the manifest hash is rejected before installing', async () => {
  const f = setup(); let child;
  try {
    rejectedFixture(f, (m) => ({ ...m, sha256: { ...m.sha256, [m.jars[0]]: 'f'.repeat(64) } }));
    child = await start(f.root); await settled(f.root);
    assert.match(child.output, /downloaded jars rejected: Downloaded jar .* does not match the manifest hash/);
    assert.equal(fs.readdirSync(path.join(f.root, 'plugins')).every((n) => n.startsWith('old-')), true);
    assert.equal(fs.existsSync(path.join(f.root, 'dev-deploy/history', sha)), false);
    assert.equal(state(f.root).deployed.sha, old);
    assert.equal(/deployments/.test(fs.readFileSync(path.join(f.root, 'gh.log'), 'utf8')), false);
  } finally { if (child) await stop(child); fs.rmSync(f.root, { recursive: true }); }
});
test('the migration build runs without the agent\'s staging secrets', async () => {
  const f = setup(); let child;
  try {
    rejectedFixture(f, (m) => m); // a valid manifest on the default path
    child = await start(f.root); const status = await settled(f.root);
    assert.equal(status.deployed.sha, sha); assert.equal(status.failed, null);
  } finally { if (child) await stop(child); fs.rmSync(f.root, { recursive: true }); }
});
test('a copy error while installing marks the deploy failed and is not retried', { skip: process.getuid?.() === 0 }, async () => {
  const f = setup(); let child; const plugins = path.join(f.root, 'plugins');
  try {
    rejectedFixture(f, (m) => m);
    // Read-only plugins directory: the staging copy cannot be created.
    fs.chmodSync(plugins, 0o555);
    child = await start(f.root, { POLL_SECONDS: '0.3' }); await settled(f.root);
    await delay(1500);
    assert.equal(state(f.root).failed, sha);
    assert.match(child.output, /installing .* failed/);
    const posts = fs.readFileSync(path.join(f.root, 'gh.log'), 'utf8').split('\n').filter((l) => /-X POST repos\/.*\/deployments( |$)/.test(l));
    assert.equal(posts.length, 1, 'one deployment record, not one per poll');
    assert.equal(fs.readdirSync(plugins).every((n) => n.startsWith('old-')), true);
  } finally { fs.chmodSync(plugins, 0o755); if (child) await stop(child); fs.rmSync(f.root, { recursive: true }); }
});

test('the control socket is private to the agent user', async () => {
  const f = setup(); let child;
  try {
    child = await start(f.root);
    assert.equal(fs.statSync(path.join(f.root, 'dev-deploy/control.sock')).mode & 0o777, 0o600);
  } finally { if (child) await stop(child); fs.rmSync(f.root, { recursive: true }); }
});
test('maintenance-arm accepts a guard file path with spaces', async () => {
  const f = setup(); let child;
  try {
    child = await start(f.root);
    const file = path.join(f.root, 'approval with spaces.json');
    fs.copyFileSync(path.join(f.root, 'approval.json'), file);
    assert.match(await ctl(f.root, 'maintenance-arm ' + file), /armed/);
  } finally { if (child) await stop(child); fs.rmSync(f.root, { recursive: true }); }
});
test('the saved original jars are not overwritten by a later first-time deploy', async () => {
  const f = setup(); let child;
  try {
    rejectedFixture(f, (m) => m);
    fs.writeFileSync(path.join(f.root, 'fail-boot'), '1');
    const pre = path.join(f.root, 'dev-deploy/history/pre-agent'); fs.mkdirSync(pre);
    fs.writeFileSync(path.join(pre, 'original.jar'), Buffer.from(fixtureJars.Treasury, 'base64'));
    const original = fs.readFileSync(path.join(pre, 'original.jar'));
    // Nothing recorded as deployed, so the agent looks for what to go back to.
    const stateFile = path.join(f.root, 'dev-deploy/state.json');
    fs.writeFileSync(stateFile, JSON.stringify({ paused: false, deployed: null, failed: null }));
    fs.writeFileSync(path.join(f.root, 'plugins/current-treasury.jar'), Buffer.from(fixtureJars.Treasury, 'base64'));
    child = await start(f.root); await settled(f.root);
    assert.deepEqual(fs.readFileSync(path.join(pre, 'original.jar')), original);
    assert.equal(fs.existsSync(path.join(pre, 'current-treasury.jar')), false);
  } finally { if (child) await stop(child); fs.rmSync(f.root, { recursive: true }); }
});
