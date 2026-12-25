import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { checkReports, parseSuite } from './profile-report.mjs';

const script = path.join(path.dirname(fileURLToPath(import.meta.url)), 'profile-report.mjs');
const report = (name, { tests, skipped = 0, failures = 0 }) =>
  `<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="${name}" tests="${tests}" skipped="${skipped}" failures="${failures}" errors="0" timestamp="2026-12-25T00:00:00" hostname="h" time="1.0">\n<testcase name="a" classname="${name}" time="0.1"/>\n</testsuite>\n`;
function results(files) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'profile-report-'));
  for (const [name, counts] of Object.entries(files)) fs.writeFileSync(path.join(dir, `TEST-${name}.xml`), report(name, counts));
  return dir;
}
const NAME = 'net.democracycraft.inttests.lifecycle.TaxCycleLifecycleTest';

test('a class that executed its tests passes', () => {
  const dir = results({ [NAME]: { tests: 3 } });
  try { assert.deepEqual(checkReports(dir, ['TaxCycleLifecycleTest']), []); } finally { fs.rmSync(dir, { recursive: true }); }
});

test('a class whose tests were skipped fails', () => {
  const dir = results({ [NAME]: { tests: 3, skipped: 3 } });
  try {
    const [problem] = checkReports(dir, ['TaxCycleLifecycleTest']);
    assert.match(problem, /3 of 3 tests were skipped/);
  } finally { fs.rmSync(dir, { recursive: true }); }
});

test('a class that executed zero tests, or has no report, fails', () => {
  const dir = results({ [NAME]: { tests: 0 } });
  try {
    assert.match(checkReports(dir, ['TaxCycleLifecycleTest'])[0], /executed no tests/);
    assert.match(checkReports(dir, ['TaxConfigPublicationTest'])[0], /no test report/);
    assert.match(checkReports(path.join(dir, 'missing'), ['TaxCycleLifecycleTest'])[0], /no test report/);
    assert.match(checkReports(dir, [])[0], /no test classes/);
  } finally { fs.rmSync(dir, { recursive: true }); }
});

test('a class name does not match a longer name that merely ends the same way', () => {
  const dir = results({ 'pkg.NotTaxCycleLifecycleTest': { tests: 1 } });
  try { assert.match(checkReports(dir, ['TaxCycleLifecycleTest'])[0], /no test report/); } finally { fs.rmSync(dir, { recursive: true }); }
});

test('the command line exits 1 on a skipped class and 0 on a clean one', () => {
  const skipped = results({ [NAME]: { tests: 2, skipped: 2 } });
  const clean = results({ [NAME]: { tests: 2 } });
  try {
    const bad = spawnSync(process.execPath, [script, skipped, 'TaxCycleLifecycleTest'], { encoding: 'utf8' });
    assert.equal(bad.status, 1);
    assert.match(bad.stderr, /profile check failed/);
    assert.equal(spawnSync(process.execPath, [script, clean, 'TaxCycleLifecycleTest'], { encoding: 'utf8' }).status, 0);
    assert.equal(spawnSync(process.execPath, [script], { encoding: 'utf8' }).status, 2);
  } finally { fs.rmSync(skipped, { recursive: true }); fs.rmSync(clean, { recursive: true }); }
});

test('parseSuite reads the first testsuite element', () => {
  assert.deepEqual(parseSuite(report('a.B', { tests: 4, skipped: 1, failures: 2 })), { name: 'a.B', tests: 4, skipped: 1, failures: 2 });
  assert.equal(parseSuite('<nothing/>'), null);
});
