import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const dir = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', 'workflows');
const workflows = fs.readdirSync(dir)
  .filter((name) => name.endsWith('.yml'))
  .map((name) => ({ name, text: fs.readFileSync(path.join(dir, name), 'utf8') }));

const REGISTRY_SECRETS = /secrets\.(HARBOR_[A-Z_]+|REPO_[A-Z_]+)/;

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

test('every job that uses Harbor or Maven publishing secrets declares an environment', () => {
  const using = [];
  for (const { name, text } of workflows) {
    for (const job of jobsOf(text)) {
      if (REGISTRY_SECRETS.test(job.text)) using.push({ name, job });
    }
  }
  assert.ok(using.length >= 6, 'finds the publishing jobs');
  for (const { name, job } of using) {
    const env = /^ {4}environment: (.+)$/m.exec(job.text)?.[1];
    assert.ok(env, `${name}:${job.id} declares an environment`);
    assert.match(env, /production-publish/, `${name}:${job.id} uses production-publish on main`);
    if (/development-publish/.test(env)) {
      assert.match(env, /github\.ref == 'refs\/heads\/main' && 'production-publish' \|\| 'development-publish'/);
    }
  }
});
