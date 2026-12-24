import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { DEFAULT_SECONDS, githubPlan, listClasses, parseTimings, patterns, plan, select } from './shards.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const script = path.join(here, 'shards.mjs');
const sourceRoot = path.join(here, '../../integration-tests/tests/src/test/java');
const timings = JSON.parse(fs.readFileSync(path.join(here, 'test-timings.json'), 'utf8'));

const cls = (name, isTest = true) => ({ name, test: isTest });
/** `count` test classes named pkg.T000…, each lasting `seconds(i)`. */
function suite(count, seconds = () => 10) {
  const classes = Array.from({ length: count }, (_, i) => cls(`pkg.T${String(i).padStart(3, '0')}`));
  return { classes, timings: Object.fromEntries(classes.map((c, i) => [c.name, seconds(i)])) };
}
const assigned = (result) => result.shards.flatMap((shard) => shard.classes);
const PACKAGE = 'net.democracycraft.inttests';
/** A test class directly in the suite's root package, which select_tests.py names one by one. */
const topLevelTest = () => listClasses().find((c) => c.test && c.name.lastIndexOf('.') === PACKAGE.length).name;

// ── The real suite ───────────────────────────────────────────────────────────

test('every source file of the suite is in exactly one shard', () => {
  const classes = listClasses();
  assert.ok(classes.length > 100, `expected the live suite, found ${classes.length} classes`);
  const result = plan({ classes, timings });

  assert.equal(result.mode, 'sharded');
  assert.ok(result.shards.length > 1);
  assert.deepEqual(assigned(result).sort(), classes.map((c) => c.name));
  for (const shard of result.shards) {
    assert.deepEqual(shard.tests, shard.classes.flatMap((name) => [name, `${name}$*`]));
  }
});

// The shard lists are built from file names. A second top-level class in a file
// would be a test class no list mentions, and so would never run in CI.
test('every source file of the suite declares one top-level type, named after the file', () => {
  const declaration = /^(?:(?:public|final|abstract|sealed|non-sealed|strictfp)\s+)*(?:class|interface|enum|record|@interface)\s+(\w+)/gm;
  for (const { name } of listClasses()) {
    const source = fs.readFileSync(path.join(sourceRoot, `${name.split('.').join('/')}.java`), 'utf8');
    assert.deepEqual([...source.matchAll(declaration)].map((m) => m[1]), [name.split('.').at(-1)], name);
  }
});

test('the PR filters select_tests.py emits are split, not passed through', () => {
  const classes = listClasses();
  const single = topLevelTest();
  const result = plan({ classes, timings, filters: [`${PACKAGE}.treasury.*`, single] });

  assert.equal(result.mode, 'sharded');
  const expected = classes.map((c) => c.name).filter((name) => name.startsWith(`${PACKAGE}.treasury.`) || name === single);
  assert.ok(expected.length > 2, `expected the treasury group, found ${expected}`);
  assert.deepEqual(assigned(result).sort(), expected);
});

// ── Selection ────────────────────────────────────────────────────────────────

test('no filters select everything', () => {
  const classes = [cls('a.One'), cls('a.b.Two')];
  assert.deepEqual(select(classes, []), classes);
});

test('a package filter selects the package and its subpackages only', () => {
  const classes = [cls('pkg.treasury.A'), cls('pkg.treasury.deep.B'), cls('pkg.treasuryx.C'), cls('pkg.D')];
  assert.deepEqual(select(classes, ['pkg.treasury.*']).map((c) => c.name), ['pkg.treasury.A', 'pkg.treasury.deep.B']);
});

test('class and package filters add up', () => {
  const classes = [cls('pkg.A'), cls('pkg.B'), cls('pkg.sub.C'), cls('pkg.sub.D')];
  assert.deepEqual(select(classes, ['pkg.B', 'pkg.sub.*']).map((c) => c.name), ['pkg.B', 'pkg.sub.C', 'pkg.sub.D']);
});

for (const filter of ['*PayCommandTest', 'pkg.A.someMethod', 'pkg.Missing', 'pkg.A*', 'pkg.A$Inner']) {
  test(`a filter the planner cannot resolve (${filter}) leaves the whole selection to Gradle`, () => {
    const classes = [cls('pkg.A'), cls('pkg.B')];
    assert.equal(select(classes, ['pkg.B', filter]), null);

    const result = plan({ classes, timings: { 'pkg.A': 900, 'pkg.B': 900 }, filters: ['pkg.B', filter] });
    assert.equal(result.mode, 'passthrough');
    assert.equal(result.shards.length, 1);
    assert.deepEqual(result.shards[0].tests, ['pkg.B', filter]);
  });
}

test('filters that match no class are handed to Gradle, which fails the run', () => {
  const result = plan({ classes: [cls('pkg.A')], filters: ['other.*'] });
  assert.equal(result.mode, 'passthrough');
  assert.deepEqual(result.shards[0].tests, ['other.*']);
});

// ── Shard count ──────────────────────────────────────────────────────────────

test('the shard count follows the selected test time', () => {
  const { classes, timings: tenSeconds } = suite(100);   // 1000 s of tests
  const count = (options) => plan({ classes, timings: tenSeconds, ...options }).shards.length;

  assert.equal(count({ maxShards: 8, targetSeconds: 200 }), 5);
  assert.equal(count({ maxShards: 8, targetSeconds: 199 }), 6);
  assert.equal(count({ maxShards: 4, targetSeconds: 200 }), 4);
  assert.equal(count({ maxShards: 8, targetSeconds: 5000 }), 1);
});

test('a selection worth less than one shard runs on one runner', () => {
  const result = plan({ classes: [cls('pkg.A'), cls('pkg.B')], timings: { 'pkg.A': 30, 'pkg.B': 40 } });
  assert.equal(result.shards.length, 1);
  assert.deepEqual(result.shards[0].classes, ['pkg.A', 'pkg.B']);
});

// A shard is never quicker than its longest class, so lighter shards buy nothing.
test('no more shards are planned than the longest class makes worthwhile', () => {
  const { classes, timings: even } = suite(40);   // 39 classes of 10 s, and one of 1000 s
  const result = plan({ classes, timings: { ...even, 'pkg.T007': 1000 }, maxShards: 8, targetSeconds: 100 });

  // By test time alone 1390 s would be 8 shards. Two end the run just as soon.
  assert.deepEqual(result.shards.map((shard) => shard.seconds), [1000, 390]);
});

// Gradle fails a run whose filters match no test, so a shard of helpers alone would fail.
test('there are never more shards than classes with tests to run', () => {
  const classes = [cls('pkg.Slow'), cls('pkg.AlsoSlow'), cls('pkg.HelperOne', false), cls('pkg.HelperTwo', false)];
  const result = plan({ classes, timings: { 'pkg.Slow': 4000, 'pkg.AlsoSlow': 3000 }, maxShards: 8, targetSeconds: 100 });

  assert.equal(result.shards.length, 2);
  for (const shard of result.shards) assert.ok(shard.seconds > 0);
  assert.deepEqual(assigned(result).sort(), classes.map((c) => c.name).sort());

  // 0.1 + 0.1 + 0.1 is a shade over three times 0.1: rounding must not plan a fourth shard.
  const equal = [cls('pkg.A'), cls('pkg.B'), cls('pkg.C')];
  const tenths = plan({ classes: equal, timings: { 'pkg.A': 0.1, 'pkg.B': 0.1, 'pkg.C': 0.1 }, maxShards: 8, targetSeconds: 0.05 });
  assert.deepEqual(tenths.shards.map((shard) => shard.classes), [['pkg.A'], ['pkg.B'], ['pkg.C']]);
});

test('a selection with nothing to run still gets its one shard', () => {
  const result = plan({ classes: [cls('pkg.Helper', false)], filters: ['pkg.Helper'] });
  assert.equal(result.shards.length, 1);
  assert.deepEqual(result.shards[0].tests, ['pkg.Helper', 'pkg.Helper$*']);
});

// ── Balance ──────────────────────────────────────────────────────────────────

test('shards differ by no more than the longest class', () => {
  // Uneven durations from 1 s to 147 s, in no particular order.
  const { classes, timings: uneven } = suite(120, (i) => ((i * 37) % 147) + 1);
  const result = plan({ classes, timings: uneven, maxShards: 8, targetSeconds: 200 });

  assert.equal(result.shards.length, 8);
  const loads = result.shards.map((shard) => shard.classes.reduce((sum, name) => sum + uneven[name], 0));
  assert.ok(Math.max(...loads) - Math.min(...loads) <= 147, `loads ${loads}`);
  assert.deepEqual(result.shards.map((shard) => shard.seconds), loads);
});

test('one very long class gets a shard to itself', () => {
  const { classes, timings: even } = suite(40);
  const result = plan({ classes, timings: { ...even, 'pkg.T007': 1000 }, maxShards: 4, targetSeconds: 200 });

  const long = result.shards.find((shard) => shard.classes.includes('pkg.T007'));
  assert.deepEqual(long.classes, ['pkg.T007']);
});

test('classes that weigh nothing are spread evenly instead of piling onto one shard', () => {
  const { classes, timings: even } = suite(8, () => 300);
  const helpers = Array.from({ length: 16 }, (_, i) => cls(`pkg.support.Helper${String(i).padStart(2, '0')}`, false));
  const result = plan({ classes: [...classes, ...helpers], timings: even, maxShards: 4, targetSeconds: 200 });

  assert.deepEqual(result.shards.map((shard) => shard.classes.length), [6, 6, 6, 6]);
});

test('a test class with no recorded duration is weighed by default, a helper not at all', () => {
  const classes = [cls('pkg.Recorded'), cls('pkg.NewTest'), cls('pkg.Helper', false), cls('pkg.RecordedAsSkipped')];
  const result = plan({ classes, timings: { 'pkg.Recorded': 50, 'pkg.RecordedAsSkipped': 0 } });

  assert.equal(result.shards.length, 1);
  assert.equal(result.shards[0].seconds, 50 + DEFAULT_SECONDS);
  assert.match(result.reason, /1 of them weighed by default/);
});

test('the plan does not depend on the order the classes were listed in', () => {
  const { classes, timings: uneven } = suite(60, (i) => ((i * 53) % 97) + 1);
  const reference = plan({ classes, timings: uneven, maxShards: 6, targetSeconds: 100 });
  const reordered = [...classes].reverse();
  const rotated = [...classes.slice(23), ...classes.slice(0, 23)];

  assert.deepEqual(plan({ classes: reordered, timings: uneven, maxShards: 6, targetSeconds: 100 }), reference);
  assert.deepEqual(plan({ classes: rotated, timings: uneven, maxShards: 6, targetSeconds: 100 }), reference);
});

// ── What Gradle and GitHub are given ─────────────────────────────────────────

test('a class is passed to Gradle with a second pattern for its static nested classes', () => {
  assert.deepEqual(patterns('pkg.PayTest'), ['pkg.PayTest', 'pkg.PayTest$*']);
});

test('the job output lists the shards as the matrix and keys each shard\'s tests by it', () => {
  const { classes, timings: even } = suite(4, () => 300);
  const output = githubPlan(plan({ classes, timings: even, maxShards: 2, targetSeconds: 200 }));

  assert.deepEqual(output.shards, ['1', '2']);
  assert.deepEqual(Object.keys(output.tests), ['1', '2']);
  assert.deepEqual([...output.tests['1'], ...output.tests['2']].sort(), classes.flatMap((c) => patterns(c.name)).sort());
  assert.equal(output.tests['1'].length, 4);
});

test('the job output of a filter left to Gradle is that filter on one shard', () => {
  const output = githubPlan(plan({ classes: [cls('pkg.A')], filters: ['*PayCommandTest'] }));
  assert.deepEqual(output, { shards: ['1'], tests: { 1: ['*PayCommandTest'] } });
});

// ── Reading the source tree and the reports ──────────────────────────────────

test('classes are listed by qualified name, with package-info left out', (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'shards-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const write = (file, source) => {
    fs.mkdirSync(path.dirname(path.join(root, file)), { recursive: true });
    fs.writeFileSync(path.join(root, file), source);
  };
  write('pkg/PlainTest.java', 'class PlainTest { @Test void runs() {} }');
  write('pkg/deep/ParamTest.java', 'class ParamTest { @ParameterizedTest void runs(int n) {} }');
  write('pkg/InheritsTest.java', 'class InheritsTest extends Scenario {}');
  write('pkg/GenericTest.java', 'class GenericTest<T extends Comparable<T>> extends Scenario<T> {}');
  write('pkg/support/Helper.java', 'final class Helper { static void testify() {} }');
  write('pkg/package-info.java', 'package pkg;');
  write('pkg/notes.md', '@Test');

  assert.deepEqual(listClasses(root), [
    { name: 'pkg.GenericTest', test: true },
    { name: 'pkg.InheritsTest', test: true },
    { name: 'pkg.PlainTest', test: true },
    { name: 'pkg.deep.ParamTest', test: true },
    { name: 'pkg.support.Helper', test: false },
  ]);
});

test('class durations are read from the JUnit reports', () => {
  const report = (name, time) => `<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="${name}" tests="3" skipped="0" failures="0" errors="0" timestamp="2026-12-24T10:00:00Z" hostname="runner" time="${time}">\n  <testcase name="pays" classname="${name}" time="1.5"/>\n</testsuite>`;
  assert.deepEqual(
    parseTimings([report('pkg.b.SlowTest', '146.049'), report('pkg.a.QuickTest', '0.04'), '<html>not a report</html>', report('pkg.c.Broken', 'NaN')]),
    { 'pkg.a.QuickTest': 0, 'pkg.b.SlowTest': 146 },
  );
  assert.deepEqual(Object.keys(parseTimings([report('pkg.b.B', '1'), report('pkg.a.A', '2')])), ['pkg.a.A', 'pkg.b.B']);
});

test('the recorded durations are whole classes of the suite, in seconds', () => {
  const names = new Set(listClasses().map((c) => c.name));
  const recorded = Object.entries(timings);
  assert.ok(recorded.length > 100);
  for (const [name, seconds] of recorded) {
    assert.ok(Number.isFinite(seconds) && seconds >= 0, `${name}: ${seconds}`);
    assert.ok(!name.includes('$'), `${name} is a nested class; durations are recorded per source file`);
  }
  // Durations of classes that were since deleted are harmless, but if most of them
  // name nothing the file is being read wrong.
  assert.ok(recorded.filter(([name]) => names.has(name)).length > recorded.length / 2);
});

// ── Command line ─────────────────────────────────────────────────────────────

test('`plan --github-output` appends the plan as one job output line', (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'shards-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const output = path.join(dir, 'github-output');
  fs.writeFileSync(output, 'earlier=1\n');

  const single = topLevelTest();
  const run = spawnSync(process.execPath, [script, 'plan', '--filters', JSON.stringify([single]), '--github-output', output], { encoding: 'utf8' });
  assert.equal(run.status, 0, run.stderr);
  assert.match(run.stdout, /shard 1\/1/);

  const lines = fs.readFileSync(output, 'utf8').split('\n');
  assert.equal(lines[0], 'earlier=1');
  assert.equal(lines.length, 3);   // the earlier line, the plan, the trailing newline
  assert.ok(lines[1].startsWith('plan='));
  assert.deepEqual(JSON.parse(lines[1].slice('plan='.length)), { shards: ['1'], tests: { 1: [single, `${single}$*`] } });
});

test('`plan --shard` prints one shard as Gradle arguments, and together the shards are the plan', () => {
  const run = (...args) => spawnSync(process.execPath, [script, 'plan', ...args], { encoding: 'utf8' });
  const expected = plan({ classes: listClasses(), timings });

  for (const shard of expected.shards) {
    const printed = run('--shard', String(shard.index));
    assert.equal(printed.status, 0, printed.stderr);
    assert.deepEqual(printed.stdout.trimEnd().split('\n'), shard.tests.flatMap((pattern) => ['--tests', pattern]));
  }
  const beyond = run('--shard', String(expected.shards.length + 1));
  assert.notEqual(beyond.status, 0);
  assert.equal(beyond.stdout, '');
});

test('an empty --filters value means no filters, as the PR selection step emits for a full run', () => {
  const run = spawnSync(process.execPath, [script, 'plan', '--filters', '[]'], { encoding: 'utf8' });
  assert.equal(run.status, 0, run.stderr);
  assert.match(run.stdout, /^sharded: /);
  assert.equal(spawnSync(process.execPath, [script, 'plan', '--filters', ''], { encoding: 'utf8' }).stdout, run.stdout);
});

test('malformed --filters and unknown commands fail instead of planning a full run', () => {
  for (const filters of ['not json', '"pkg.A"', '[1]']) {
    const run = spawnSync(process.execPath, [script, 'plan', '--filters', filters], { encoding: 'utf8' });
    assert.notEqual(run.status, 0, filters);
    assert.doesNotMatch(run.stdout, /shard \d/);
  }
  assert.equal(spawnSync(process.execPath, [script, 'explode'], { encoding: 'utf8' }).status, 2);
  assert.equal(spawnSync(process.execPath, [script], { encoding: 'utf8' }).status, 2);
});
