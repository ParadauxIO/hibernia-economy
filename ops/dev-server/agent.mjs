#!/usr/bin/env node
// Deploy agent for the DemocracyCraft dev server (the sandboxed production
// clone started by start-local.sh).
//
// It owns the server process, restarting it if it crashes, and polls the
// rolling `dev-latest` release that .github/workflows/dev-server-publish.yml
// publishes from authorized `[DEPLOY]` branch commits. When that release's commit changes it:
//   1. downloads the jars into dev-deploy/history/<sha>/
//   2. stops the server
//   3. runs the economy-flyway migrations at that commit against the sandbox
//      database (started on its own with DB_ONLY=1)
//   4. replaces our plugin jars in plugins/ and starts the server again
//   5. waits for "Done (" with none of our plugins failing to enable, and
//      otherwise puts the previous jars back (migrations are not undone)
// and reports each deploy as a GitHub deployment to the democracycraft-dev
// environment.
//
//   node agent.mjs                 run the agent (what the systemd unit does)
//   node agent.mjs ctl status      ask the running agent what it is doing
//   node agent.mjs ctl pause       stop the server and stop deploying, e.g.
//                                  before running clone.sh; survives restarts
//   node agent.mjs ctl resume      start the server and deploy again
//   node agent.mjs ctl deploy      deploy the current build now, even if it
//                                  is already deployed or failed before
//   node agent.mjs ctl console <command...>
//                                  type a command into the server console
//   node agent.mjs ctl restart     stop the server and restart the agent, to
//                                  pick up a new agent.mjs (systemd brings
//                                  it back)
//
// Settings come from the environment; see hibernia-dev-server.service.

import { spawn } from 'node:child_process';
import { once } from 'node:events';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline';
import { parseManifest, sameBuild, verifyDownloadedJars } from './manifest.mjs';
import { parseGuard, loadGuard, approvedBundle, verifyBundleDirectory, verifyInstalled, PROVIDERS } from './schema-guard.mjs';

const SERVER_DIR = process.env.SERVER_DIR ?? path.join(os.homedir(), 'democracycraft-clone');
const REPO = process.env.REPO ?? 'ParadauxIO/hibernia-economy';
const RELEASE_TAG = process.env.RELEASE_TAG ?? 'dev-latest';
const ENVIRONMENT = process.env.ENVIRONMENT ?? 'democracycraft-dev';
const POLL_SECONDS = Number(process.env.POLL_SECONDS ?? 60);
const DB_PORT = process.env.DB_PORT ?? '33306';
const FLYWAY_JAVA_HOME = process.env.FLYWAY_JAVA_HOME ?? path.join(os.homedir(), '.local', 'jdks', 'graalvm-community-openjdk-25.0.2+10.1');
// The first start after a ChestShop change re-encodes ~35k item blobs, so
// this is generous.
const START_TIMEOUT_MS = Number(process.env.START_TIMEOUT_MINUTES ?? 20) * 60_000;
const STOP_TIMEOUT_MS = 5 * 60_000;
const KEEP_HISTORY = 5;

const STATE_DIR = path.join(SERVER_DIR, 'dev-deploy');
const STATE_FILE = path.join(STATE_DIR, 'state.json');
const SCHEMA_GUARD_FILE = path.join(STATE_DIR, 'schema-compatibility.json');
const HISTORY_DIR = path.join(STATE_DIR, 'history');
const CHECKOUT_DIR = path.join(STATE_DIR, 'repo');
const CONTROL_SOCKET = path.join(STATE_DIR, 'control.sock');
const PLUGINS_DIR = path.join(SERVER_DIR, 'plugins');
const START_SCRIPT = path.join(SERVER_DIR, 'start-local.sh');

const log = (...args) => console.log(`[dev-deploy ${new Date().toISOString()}]`, ...args);
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

// ---------------------------------------------------------------- state

// deployed: { sha, jars } last good deploy; failed: sha not to retry until
// `ctl deploy`; paused: stay down and don't deploy.
let state = { deployed: null, failed: null, paused: false };
const loadState = () => {
  if (fs.existsSync(STATE_FILE)) state = { ...state, ...JSON.parse(fs.readFileSync(STATE_FILE, 'utf8')) };
};
const saveState = () => {
  fs.writeFileSync(`${STATE_FILE}.tmp`, JSON.stringify(state, null, 2) + '\n');
  fs.renameSync(`${STATE_FILE}.tmp`, STATE_FILE);
};

function schemaGuard() { return loadGuard(SCHEMA_GUARD_FILE, Boolean(state.schemaGuardRequired)); }
function assertSafeStart() {
  try {
    const guard = schemaGuard();
    if (guard) verifyInstalled(guard, PLUGINS_DIR);
  } catch (error) {
    state.paused = true;
    saveState();
    throw error;
  }
}
function assertPausedMaintenance() {
  if (!state.paused || busy) throw new Error('Controller must be paused and idle');
}

// ---------------------------------------------------------------- processes

// Runs a command to completion, collecting its output (or passing it through
// when `inherit` is set). Never rejects; check `code`. The child gets our
// environment plus `env`, or only `env` when `replaceEnv` is set.
function run(cmd, args, { cwd, env, input, inherit = false, replaceEnv = false } = {}) {
  return new Promise((resolve) => {
    const child = spawn(cmd, args, {
      cwd,
      env: replaceEnv ? { ...env } : { ...process.env, ...env },
      stdio: [input === undefined ? 'ignore' : 'pipe', inherit ? 'inherit' : 'pipe', inherit ? 'inherit' : 'pipe'],
    });
    let stdout = '';
    let stderr = '';
    child.stdout?.on('data', (d) => (stdout += d));
    child.stderr?.on('data', (d) => (stderr += d));
    if (input !== undefined) child.stdin.end(input);
    child.on('error', (err) => resolve({ code: -1, stdout, stderr: String(err) }));
    child.on('close', (code) => resolve({ code, stdout, stderr }));
  });
}

async function mustRun(cmd, args, opts) {
  const result = await run(cmd, args, opts);
  if (result.code !== 0) throw new Error(`${cmd} ${args.join(' ')} exited ${result.code}: ${result.stderr.trim().slice(-500)}`);
  return result;
}

// start-local.sh in its own process group, so a hung server can be killed
// with everything it started. Every output line goes to our stdout (the
// journal) and to the current line listeners.
function startSandbox(env) {
  const child = spawn('bash', [START_SCRIPT], {
    cwd: SERVER_DIR,
    env: { ...process.env, DB_PORT, ...env },
    stdio: ['pipe', 'pipe', 'pipe'],
    detached: true,
  });
  child.lineListeners = new Set();
  child.exited = once(child, 'exit').then(([code, signal]) => ({ code, signal }));
  for (const stream of [child.stdout, child.stderr]) {
    readline.createInterface({ input: stream }).on('line', (line) => {
      console.log(line);
      for (const listener of child.lineListeners) listener(line);
    });
  }
  return child;
}

// Resolves with the first line matching one of `patterns`, or null when the
// process exits or the timeout passes first.
function waitForLine(child, patterns, timeoutMs) {
  return new Promise((resolve) => {
    const finish = (value) => {
      clearTimeout(timer);
      child.lineListeners.delete(listener);
      resolve(value);
    };
    const listener = (line) => {
      if (patterns.some((p) => p.test(line))) finish(line);
    };
    const timer = setTimeout(() => finish(null), timeoutMs);
    child.lineListeners.add(listener);
    child.exited.then(() => finish(null));
  });
}

async function stopSandbox(child, how) {
  if (child.exitCode !== null || child.signalCode !== null) return;
  how(child);
  const timeout = Symbol('timeout');
  if ((await Promise.race([child.exited, sleep(STOP_TIMEOUT_MS).then(() => timeout)])) !== timeout) return;
  log('sandbox did not stop in time; terminating it');
  try { process.kill(-child.pid, 'SIGTERM'); } catch {}
  if ((await Promise.race([child.exited, sleep(30_000).then(() => timeout)])) !== timeout) return;
  try { process.kill(-child.pid, 'SIGKILL'); } catch {}
  await child.exited;
}

// ---------------------------------------------------------------- server

let server = null;
let crashes = [];

function startServer() {
  assertSafeStart();
  if (server) return server;
  log('starting server');
  const child = startSandbox({});
  child.expectedExit = false;
  server = child;
  child.exited.then(({ code, signal }) => {
    if (server === child) server = null;
    if (child.expectedExit) return;
    log(`server exited unexpectedly (code ${code}, signal ${signal})`);
    const now = Date.now();
    crashes = crashes.filter((t) => now - t < 30 * 60_000).concat(now);
    if (crashes.length > 3) {
      log('server crashed 4 times in 30 minutes; leaving it down until `ctl resume` or the next deploy');
      return;
    }
    setTimeout(() => {
      if (!server && !busy && !state.paused) startServer();
    }, 30_000);
  });
  return child;
}

async function stopServer() {
  const child = server;
  if (!child) return;
  log('stopping server');
  child.expectedExit = true;
  await stopSandbox(child, (c) => c.stdin.write('stop\n'));
  server = null;
}

// Starts the server and judges the start: healthy once "Done (" is logged,
// unless one of `pluginNames` failed to load or enable first.
async function startServerChecked(pluginNames, jarNames) {
  const child = startServer();
  const failures = [];
  const failurePatterns = [
    ...pluginNames.map((n) => new RegExp(`Error occurred while (enabling|loading) ${n} v`)),
    ...jarNames.map((j) => new RegExp(`ERROR.*${j.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}`)),
  ];
  const onLine = (line) => {
    if (failurePatterns.some((p) => p.test(line))) failures.push(line.trim());
  };
  child.lineListeners.add(onLine);
  const done = await waitForLine(child, [/\]: Done \(/], START_TIMEOUT_MS);
  child.lineListeners.delete(onLine);
  if (!done) return { ok: false, reason: server === child ? 'server did not finish starting in time' : 'server exited while starting' };
  if (failures.length) return { ok: false, reason: failures[0] };
  return { ok: true };
}

// ---------------------------------------------------------------- plugins

// The plugin.yml name of a jar, or null for jars without one.
async function pluginName(jar) {
  const { stdout } = await run('unzip', ['-p', jar, 'plugin.yml', 'paper-plugin.yml']);
  return stdout.match(/^name:\s*['"]?([^'"\s]+)/m)?.[1] ?? null;
}

// Jars in plugins/ that provide one of `names`, whatever their file name, so
// a version bump doesn't leave the old jar loaded next to the new one.
async function installedJarsFor(names) {
  const found = [];
  for (const file of fs.readdirSync(PLUGINS_DIR)) {
    if (!file.endsWith('.jar')) continue;
    const name = await pluginName(path.join(PLUGINS_DIR, file));
    if (name && names.includes(name)) found.push(file);
  }
  return found;
}

// Copies into plugins/.incoming first, so a failed copy leaves plugins/ as it was,
// then swaps the jars in with renames.
async function installJars(fromDir, jars, replacingNames) {
  const incoming = path.join(PLUGINS_DIR, '.incoming');
  fs.rmSync(incoming, { recursive: true, force: true });
  fs.mkdirSync(incoming, { recursive: true });
  try {
    for (const jar of jars) fs.copyFileSync(path.join(fromDir, jar), path.join(incoming, jar));
    const staged = fs.readdirSync(incoming).sort();
    if (JSON.stringify(staged) !== JSON.stringify([...jars].sort())) throw new Error('staged jars do not match the bundle');
    for (const file of await installedJarsFor(replacingNames)) fs.rmSync(path.join(PLUGINS_DIR, file));
    for (const jar of jars) fs.renameSync(path.join(incoming, jar), path.join(PLUGINS_DIR, jar));
  } finally {
    fs.rmSync(incoming, { recursive: true, force: true });
  }
}

function pruneHistory(keep) {
  const dirs = fs.readdirSync(HISTORY_DIR)
    .filter((d) => !keep.includes(d) && d !== 'pre-agent')
    .map((d) => ({ d, mtime: fs.statSync(path.join(HISTORY_DIR, d)).mtimeMs }))
    .sort((a, b) => b.mtime - a.mtime);
  for (const { d } of dirs.slice(KEEP_HISTORY)) fs.rmSync(path.join(HISTORY_DIR, d), { recursive: true });
}

// ---------------------------------------------------------------- github

async function fetchManifest() {
  const { code, stdout } = await run('gh', ['release', 'download', RELEASE_TAG, '-R', REPO, '-p', 'manifest.json', '-O', '-']);
  if (code !== 0) return null; // no release, or it is being replaced right now
  try { return JSON.parse(stdout); } catch { return null; }
}

async function createDeployment(sha) {
  const { code, stdout, stderr } = await run('gh', ['api', '-X', 'POST', `repos/${REPO}/deployments`, '--input', '-'], {
    input: JSON.stringify({
      ref: sha,
      environment: ENVIRONMENT,
      auto_merge: false,
      required_contexts: [],
      description: 'Plugin bundle deployed by the dev server agent',
    }),
  });
  if (code !== 0) {
    log(`could not create GitHub deployment: ${stderr.trim()}`);
    return null;
  }
  return JSON.parse(stdout).id;
}

async function reportDeployment(id, deployState, description) {
  if (!id) return;
  const { code, stderr } = await run('gh', ['api', '-X', 'POST', `repos/${REPO}/deployments/${id}/statuses`, '--input', '-'], {
    input: JSON.stringify({ state: deployState, description: description.slice(0, 140) }),
  });
  if (code !== 0) log(`could not report deployment status: ${stderr.trim()}`);
}

// ---------------------------------------------------------------- deploy

async function migrate(sha) {
  if (!fs.existsSync(path.join(CHECKOUT_DIR, '.git'))) {
    await mustRun('git', ['clone', '--filter=blob:none', '--no-checkout', `https://github.com/${REPO}.git`, CHECKOUT_DIR]);
  }
  await mustRun('git', ['-C', CHECKOUT_DIR, 'fetch', '--quiet', 'origin', sha]);
  await mustRun('git', ['-C', CHECKOUT_DIR, 'checkout', '--quiet', '--force', '--detach', sha]);

  log('starting sandbox database for migrations');
  const db = startSandbox({ DB_ONLY: '1' });
  try {
    if (!(await waitForLine(db, [/Sandbox database is up/], 5 * 60_000))) throw new Error('sandbox database did not start');
    const schema = 's80037_economy';
    // Supplied by the Infisical launcher; never read a local credential file.
    const password = process.env.SANDBOX_DB_PASSWORD;
    if (!password) throw new Error('Missing SANDBOX_DB_PASSWORD; launch through infisical_secrets.py');
    const result = await run('sh', [
      './gradlew', '--no-daemon', '--quiet', ':economy-flyway:flywayMigrate',
      `-PflywayUrl=jdbc:mysql://127.0.0.1:${DB_PORT}/${schema}`, `-PflywaySchema=${schema}`,
    ], {
      cwd: CHECKOUT_DIR,
      // Only what Gradle and Flyway need: the checkout being built is not ours to trust
      // with the staging secrets in this process's environment.
      replaceEnv: true,
      env: {
        HOME: os.homedir(),
        JAVA_HOME: FLYWAY_JAVA_HOME,
        PATH: `${FLYWAY_JAVA_HOME}/bin:${process.env.PATH}`,
        FLYWAY_USER: 'sandbox',
        FLYWAY_PASSWORD: password,
      },
      inherit: true,
    });
    if (result.code !== 0) throw new Error(`flywayMigrate exited ${result.code}`);
  } finally {
    await stopSandbox(db, (c) => c.stdin.end());
  }
}

async function deploy(manifest) {
  const { sha, jars } = manifest; // already through parseManifest in check()
  const short = sha.slice(0, 7);
  log(`deploying ${short}: ${jars.join(', ')}`);

  const dir = path.join(HISTORY_DIR, sha);
  fs.rmSync(dir, { recursive: true, force: true });
  fs.mkdirSync(dir, { recursive: true });
  await mustRun('gh', ['release', 'download', RELEASE_TAG, '-R', REPO, '-D', dir,
    ...jars.flatMap((j) => ['-p', j]), '-p', 'manifest.json']);
  // The release is recreated on every push; make sure these files all came
  // from the build we meant to deploy, and are the bytes the manifest names.
  let downloaded;
  try { downloaded = parseManifest(JSON.parse(fs.readFileSync(path.join(dir, 'manifest.json'), 'utf8'))); }
  catch (error) { log(`downloaded manifest rejected: ${error.message}`); fs.rmSync(dir, { recursive: true }); return; }
  if (!sameBuild(downloaded, manifest)) {
    log('release changed while downloading; trying again on the next poll');
    fs.rmSync(dir, { recursive: true });
    return;
  }
  try { verifyDownloadedJars(downloaded, dir); }
  catch (error) {
    log(`downloaded jars rejected: ${error.message}`);
    fs.rmSync(dir, { recursive: true });
    return;
  }

  const deploymentId = await createDeployment(sha);
  await reportDeployment(deploymentId, 'in_progress', `Deploying ${short}`);
  const names = (await Promise.all(jars.map((j) => pluginName(path.join(dir, j))))).filter(Boolean);

  // What to go back to: the last good deploy, or, the first time, whatever
  // jars were installed before the agent took over.
  let previous;
  if (state.deployed && fs.existsSync(path.join(HISTORY_DIR, state.deployed.sha))) {
    previous = { dir: path.join(HISTORY_DIR, state.deployed.sha), jars: state.deployed.jars };
  } else {
    const preDir = path.join(HISTORY_DIR, 'pre-agent');
    const kept = fs.existsSync(preDir) ? fs.readdirSync(preDir).filter((f) => f.endsWith('.jar')) : [];
    if (kept.length && !state.deployed) {
      // Saved before the first deploy and nothing has been deployed since: those are
      // the original jars. Do not overwrite them with whatever is installed now.
      previous = { dir: preDir, jars: kept };
    } else {
      // The first deploy keeps the original jars in pre-agent. A later deploy whose
      // history entry is missing saves the installed (last deployed) jars under that
      // entry instead, so the original jars are left as they were.
      const saveDir = state.deployed ? path.join(HISTORY_DIR, state.deployed.sha) : preDir;
      fs.mkdirSync(saveDir, { recursive: true });
      const existing = await installedJarsFor(names);
      for (const file of existing) fs.copyFileSync(path.join(PLUGINS_DIR, file), path.join(saveDir, file));
      previous = { dir: saveDir, jars: existing };
    }
  }

  const guard = schemaGuard();
  if (guard) verifyBundleDirectory(approvedBundle(guard, sha, jars), dir);
  await stopServer();
  try {
    await migrate(sha);
  } catch (err) {
    log(`migration failed: ${err.message}`);
    state.failed = sha;
    saveState();
    startServer();
    await reportDeployment(deploymentId, 'failure', `Migrations failed for ${short}; kept the previous plugins`);
    return;
  }

  try {
    await installJars(dir, jars, names);
    verifyDownloadedJars(downloaded, PLUGINS_DIR);
  } catch (err) {
    // Mark the build failed so the next poll does not repeat the whole deploy.
    log(`installing ${short} failed: ${err.message}`);
    state.failed = sha;
    saveState();
    await restorePrevious({ previous, names, guard, deploymentId, reason: `installing the jars failed: ${err.message}` });
    return;
  }
  const result = await startServerChecked(names, jars);
  if (result.ok) {
    log(`deployed ${short}`);
    state.deployed = { sha, jars };
    state.failed = null;
    saveState();
    pruneHistory([sha]);
    await reportDeployment(deploymentId, 'success', `Running ${short}`);
    return;
  }

  log(`deploy of ${short} is unhealthy (${result.reason}); restoring the previous plugins`);
  state.failed = sha;
  saveState();
  await restorePrevious({ previous, names, guard, deploymentId, reason: result.reason });
}

// Puts the previous jars back and starts the server on them, checking that it came up.
async function restorePrevious({ previous, names, guard, deploymentId, reason }) {
  await stopServer();
  if (guard) {
    try { verifyBundleDirectory(approvedBundle(guard, state.deployed?.sha, previous.jars), previous.dir); }
    catch (error) {
      state.paused = true;
      saveState();
      await reportDeployment(deploymentId, 'failure', `Schema guard blocked incompatible rollback; maintenance paused`);
      return;
    }
  }
  try {
    await installJars(previous.dir, previous.jars, names);
  } catch (error) {
    log(`restoring the previous plugins failed: ${error.message}; pausing`);
    state.paused = true;
    saveState();
    await reportDeployment(deploymentId, 'failure', `Rollback failed (${error.message}); paused`);
    return;
  }
  const back = await startServerChecked(names, previous.jars);
  if (!back.ok) log(`the previous plugins did not start cleanly either: ${back.reason}`);
  await reportDeployment(deploymentId, 'failure',
    back.ok ? `Rolled back: ${reason}` : `Rolled back, but the previous plugins are unhealthy: ${back.reason}`);
}

let busy = false;
let lastRejected = null;

async function check({ force = false } = {}) {
  if (busy || state.paused) return;
  busy = true;
  try {
    const raw = await fetchManifest();
    if (!raw) return;
    let manifest;
    try { manifest = parseManifest(raw); }
    catch (error) {
      // Nothing from an unvalidated manifest reaches a path, a ref or a command.
      const message = `dev-latest manifest rejected: ${error.message}`;
      if (message !== lastRejected) log(message);
      lastRejected = message;
      return;
    }
    lastRejected = null;
    if (!force && (manifest.sha === state.deployed?.sha || manifest.sha === state.failed)) return;
    const guard = schemaGuard();
    if (guard) {
      try { approvedBundle(guard, manifest.sha, manifest.jars); }
      catch { log('dev-latest is not approved by the schema guard; keeping the current bundle'); return; }
    }
    await deploy(manifest);
  } catch (err) {
    log(`deploy failed: ${err.stack ?? err}`);
    if (!server && !state.paused) startServer();
  } finally {
    busy = false;
  }
}

// ---------------------------------------------------------------- control

async function handleControl(line) {
  // `argument` keeps the text after the command whole, for paths with spaces.
  const text = line.trim();
  const space = text.indexOf(' ');
  const command = space < 0 ? text : text.slice(0, space);
  const argument = space < 0 ? '' : text.slice(space + 1).trim();
  const rest = argument ? argument.split(' ') : [];
  switch (command) {
    case 'status':
      return JSON.stringify({ ...state, serverRunning: Boolean(server), busy }, null, 2);
    case 'console':
      if (!server) return 'server is not running';
      server.stdin.write(rest.join(' ') + '\n');
      return 'sent';
    case 'pause':
      state.paused = true;
      saveState();
      while (busy) await sleep(1000);
      await stopServer();
      return 'paused; the server is stopped and deploys are off';
    case 'resume':
      if (state.staged) throw new Error('Adopt the boot-verified staged bundle before resuming');
      const resumeGuard = schemaGuard();
      if (resumeGuard) approvedBundle(resumeGuard, state.deployed?.sha, state.deployed?.jars);
      assertSafeStart();
      state.paused = false;
      saveState();
      crashes = [];
      if (!busy) startServer();
      check();
      return 'resumed';
    case 'deploy':
      if (busy) return 'a deploy is already running';
      check({ force: true });
      return 'deploying the current dev-latest build';
    case 'maintenance-arm': {
      assertPausedMaintenance();
      if (server) throw new Error('Stop the server before arming schema maintenance');
      const guard = parseGuard(fs.readFileSync(argument, 'utf8'));
      // Persist the requirement first: a crash before the marker is written fails closed.
      state.schemaGuardRequired = true;
      saveState();
      fs.writeFileSync(`${SCHEMA_GUARD_FILE}.tmp`, JSON.stringify(guard, null, 2) + '\n', { mode: 0o600 });
      fs.renameSync(`${SCHEMA_GUARD_FILE}.tmp`, SCHEMA_GUARD_FILE);
      return 'Schema guard armed; maintenance remains paused';
    }
    case 'maintenance-install': {
      assertPausedMaintenance();
      if (server) throw new Error('Stop the server before maintenance installation');
      const bundle = approvedBundle(schemaGuard(), rest[0]);
      const directory = path.join(HISTORY_DIR, bundle.sha);
      verifyBundleDirectory(bundle, directory);
      busy = true;
      try {
        // Persist intent first. Interrupted copying cannot auto-start after a process restart.
        state.staged = { sha: bundle.sha, jars: bundle.jars, bootVerified: false };
        saveState();
        await installJars(directory, bundle.jars, PROVIDERS);
        verifyBundleDirectory(bundle, PLUGINS_DIR);
      } finally { busy = false; }
      return 'Approved complete bundle installed; still paused; boot not accepted';
    }
    case 'maintenance-boot': {
      assertPausedMaintenance();
      if (server || state.staged?.sha !== rest[0]) throw new Error('Expected stopped staged bundle');
      const bundle = approvedBundle(schemaGuard(), rest[0]);
      verifyBundleDirectory(bundle, PLUGINS_DIR);
      state.staged.bootVerified = false;
      saveState();
      busy = true;
      try {
        const result = await startServerChecked(PROVIDERS, bundle.jars);
        if (!result.ok) {
          await stopServer();
          return `Boot failed; no rollback performed; maintenance remains paused: ${result.reason}`;
        }
        state.staged.bootVerified = true;
        saveState();
        return 'Boot smoke passed; polling and crash restart remain paused; acceptance/adoption still required';
      } catch (error) {
        await stopServer();
        throw error;
      } finally { busy = false; }
    }
    case 'maintenance-adopt': {
      assertPausedMaintenance();
      if (!server || state.staged?.sha !== rest[0] || !state.staged.bootVerified) throw new Error('Staged running bundle must pass boot before adoption');
      const bundle = approvedBundle(schemaGuard(), rest[0]);
      verifyBundleDirectory(bundle, PLUGINS_DIR);
      state.deployed = { sha: bundle.sha, jars: bundle.jars };
      state.failed = null;
      state.staged = null;
      saveState();
      return 'Compatible bundle adopted; controller remains paused until explicit resume';
    }
    case 'restart':
      // Stops the server cleanly and exits non-zero, so systemd
      // (Restart=on-failure) starts the agent again with its file as it is
      // now. How to pick up a new agent.mjs without root.
      while (busy) await sleep(1000);
      await stopServer();
      setTimeout(() => process.exit(75), 500);
      return 'server stopped; the agent restarts in about 30 seconds';
    default:
      return `unknown command: ${command}`;
  }
}

function listenForControl() {
  fs.rmSync(CONTROL_SOCKET, { force: true });
  const server = net.createServer((socket) => {
    readline.createInterface({ input: socket }).once('line', async (line) => {
      try { socket.end((await handleControl(line)) + '\n'); }
      catch (error) { log(`control rejected: ${error.message}`); socket.end(`ERROR: ${error.message}\n`); }
    });
  });
  // The console is typed into through this socket, so it is created owner-only: the umask
  // applies when listen() binds, and the chmod keeps the mode if the umask is ignored.
  const previous = process.umask(0o177);
  try {
    server.listen(CONTROL_SOCKET, () => fs.chmodSync(CONTROL_SOCKET, 0o600));
  } finally {
    process.umask(previous);
  }
}

function sendControl(args) {
  const socket = net.createConnection(CONTROL_SOCKET, () => socket.write(args.join(' ') + '\n'));
  socket.pipe(process.stdout);
  socket.on('error', (err) => {
    console.error(`agent not reachable on ${CONTROL_SOCKET}: ${err.message}`);
    process.exitCode = 1;
  });
}

// ---------------------------------------------------------------- main

async function main() {
  if (process.env.STAGING_SECRET_SCOPE !== 'staging' || !process.env.SANDBOX_DB_PASSWORD) {
    throw new Error('Launch the agent through infisical_secrets.py staging');
  }
  fs.mkdirSync(HISTORY_DIR, { recursive: true });
  loadState();
  listenForControl();

  let stopping = false;
  for (const signal of ['SIGTERM', 'SIGINT']) {
    process.on(signal, async () => {
      if (stopping) return;
      stopping = true;
      log(`${signal}; stopping server`);
      await stopServer();
      fs.rmSync(CONTROL_SOCKET, { force: true });
      process.exit(0);
    });
  }

  if (state.paused) {
    log('paused; run `ctl resume` to start the server');
  } else {
    // Deploy a build that landed while the agent was down before starting,
    // rather than starting the server only to bounce it straight away.
    await check();
    if (!server && !state.paused) startServer();
  }

  for (;;) {
    await sleep(POLL_SECONDS * 1000);
    await check();
  }
}

if (process.argv[2] === 'ctl') sendControl(process.argv.slice(3));
else if (process.env.STAGING_SECRET_SCOPE !== 'staging') {
  // Replace this process so existing systemd units retain their signal/PID semantics.
  // Node 22.15+ supports execve; older runtimes must use the explicit unit launcher.
  if (typeof process.execve !== 'function') {
    throw new Error('Launch through infisical_secrets.py staging or use Node 22.15+');
  }
  process.execve('/usr/bin/python3', [
    '/usr/bin/python3', path.join(STATE_DIR, 'infisical_secrets.py'), 'staging', '--',
    process.execPath, ...process.argv.slice(1),
  ], process.env);
} else main();
