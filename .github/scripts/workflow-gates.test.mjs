import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const dir = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', 'workflows');
const workflows = fs.readdirSync(dir)
  .filter((name) => name.endsWith('.yml'))
  .map((name) => ({ name, text: fs.readFileSync(path.join(dir, name), 'utf8') }));

const GATE = './.github/workflows/ci-gate-wait.yml';

// Splits the text of a workflow into its jobs: keys indented two spaces under `jobs:`.
function jobsOf(text) {
  const lines = text.split('\n');
  const start = lines.findIndex((line) => line === 'jobs:');
  if (start < 0) return [];
  const jobs = [];
  for (const line of lines.slice(start + 1)) {
    const key = /^ {2}([A-Za-z0-9_-]+):\s*$/.exec(line);
    if (key) jobs.push({ id: key[1], lines: [] });
    else if (jobs.length > 0) jobs[jobs.length - 1].lines.push(line);
  }
  return jobs.map((job) => ({ id: job.id, text: job.lines.join('\n') }));
}

const logsInToHarbor = (text) => text.includes('secrets.HARBOR_');

test('the gate workflow waits for the full main CI with read-only permissions and a long enough timeout', () => {
  const gate = workflows.find((w) => w.name === 'ci-gate-wait.yml')?.text;
  assert.ok(gate, 'ci-gate-wait.yml exists');
  assert.match(gate, /^on:\n {2}workflow_call:/m);
  assert.match(gate, /python3 ops\/plugin-deploy\/ci_gate\.py/);
  assert.match(gate, /contents: read/);
  assert.match(gate, /actions: read/);
  const minutes = Number(/timeout-minutes: (\d+)/.exec(gate)?.[1]);
  assert.ok(minutes * 60 >= 6000, `timeout ${minutes} min must cover the script's 6,000 s`);
});

test('every main release path that logs in to Harbor or publishes a release calls the gate', () => {
  const mustGate = workflows.filter(({ name, text }) => {
    // Manual-only workflows restricted to main re-package a pinned image and do not follow a merge.
    if (name === 'treasury-statecraft-hotfix.yml') return false;
    return logsInToHarbor(text) || /gh release create "\$TAG"/.test(text);
  });
  assert.deepEqual(
    mustGate.map((w) => w.name).sort(),
    ['economy-explorer-docker.yml', 'plugin-release.yml', 'treasury-rest-api-docker.yml'],
  );
  for (const { name, text } of mustGate) {
    const gateJobs = jobsOf(text).filter((job) => job.text.includes(`uses: ${GATE}`));
    assert.equal(gateJobs.length, 1, `${name} calls the gate once`);
    const [gate] = gateJobs;
    assert.match(gate.text, /if: .*github\.ref == 'refs\/heads\/main'/, `${name} runs the gate on main`);
    const publishing = jobsOf(text).filter((job) => job.id !== gate.id
      && (logsInToHarbor(job.text) || /secrets\.REPO_PASS|gh release create/.test(job.text)));
    assert.ok(publishing.length > 0, `${name} has a publishing job`);
    for (const job of publishing) {
      assert.match(job.text, new RegExp(`needs:.*\\b${gate.id}\\b`), `${name}:${job.id} needs the gate`);
    }
  }
});

test('image builds state the test and gate results explicitly', () => {
  for (const name of ['treasury-rest-api-docker.yml', 'economy-explorer-docker.yml']) {
    const build = jobsOf(workflows.find((w) => w.name === name).text).find((job) => job.id === 'build-and-push');
    assert.match(build.text, /needs: \[test, ci\]/, name);
    assert.match(build.text, /!cancelled\(\)/, name);
    assert.match(build.text, /needs\.test\.result == 'success'/, name);
    assert.match(build.text, /github\.ref != 'refs\/heads\/main' \|\| needs\.ci\.result == 'success'/, name);
  }
});

test('production image workflows push only while the commit is still the head of main', () => {
  for (const name of ['treasury-rest-api-docker.yml', 'economy-explorer-docker.yml']) {
    const text = workflows.find((w) => w.name === name)?.text;
    assert.ok(text, `${name} exists`);
    assert.match(text, /id: head\n/, `${name} checks the head of main`);
    assert.match(text, /commits\/main/, `${name} reads the head of main`);
    const harborSteps = text.split('\n      - name: ').filter((step) => step.includes('HARBOR_REGISTRY') && !step.startsWith('Check'));
    assert.ok(harborSteps.length > 0, `${name} has registry steps`);
    for (const step of harborSteps) {
      assert.match(step, /if: steps\.head\.outputs\.current == 'true'/, `${name}: "${step.split('\n')[0]}" waits for the head check`);
    }
  }
});
