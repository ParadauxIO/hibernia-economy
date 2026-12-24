#!/usr/bin/env node
// Splits the live integration suite into balanced shards for CI.
//
// The suite runs its classes one after another against a single Paper server, so
// its wall-clock time is the sum of every class. CI instead runs several copies of
// ops/integration/run.sh side by side, each with its own server, REST API and
// database, and each given a disjoint list of test classes by this planner:
//
//   node ops/integration/shards.mjs plan                      # the whole suite
//   node ops/integration/shards.mjs plan --filters '["net.democracycraft.inttests.treasury.*"]'
//   node ops/integration/shards.mjs plan --shard 3 | xargs bash ops/integration/run.sh --   # run one locally
//   node ops/integration/shards.mjs timings <dir>...          # refresh test-timings.json
//
// Every .java file under the suite's source root is assigned to exactly one shard,
// test class or not, so a shard list never depends on recognising what a test looks
// like: a helper class is a `--tests` pattern that matches nothing. Recorded class
// durations (test-timings.json) only decide how the classes are balanced. A class
// with no recorded duration gets a default weight, so stale timings cost balance,
// never coverage. `./gradlew :tests:test --test-dry-run` with a shard's patterns
// lists what it would run, without a server.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SOURCE_ROOT = path.join(HERE, '../../integration-tests/tests/src/test/java');
const TIMINGS_FILE = path.join(HERE, 'test-timings.json');

/** Weight for a test class that has no recorded duration yet (above the median class). */
export const DEFAULT_SECONDS = 8;
/** The most runners one run fans out to, however long the suite grows. */
const MAX_SHARDS = 16;
/**
 * The least test time worth a shard: each one builds and boots for about two minutes
 * before its first test, so a shard carrying less than that is mostly overhead.
 */
const TARGET_SECONDS = 120;

const TEST_ANNOTATION = /@(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b/;
// A class that only inherits its tests still has to be weighed as a test class.
const EXTENDS = /\bclass\s+\w+(\s*<[^{]*>)?\s+extends\s/;

/** Every top-level class under `root`: `{ name, test }`, where `test` only informs the weight. */
export function listClasses(root = SOURCE_ROOT) {
  const classes = [];
  const walk = (dir) => {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const file = path.join(dir, entry.name);
      if (entry.isDirectory()) walk(file);
      else if (entry.name.endsWith('.java') && entry.name !== 'package-info.java') {
        const source = fs.readFileSync(file, 'utf8');
        classes.push({
          name: path.relative(root, file).slice(0, -'.java'.length).split(path.sep).join('.'),
          test: TEST_ANNOTATION.test(source) || EXTENDS.test(source),
        });
      }
    }
  };
  walk(root);
  return classes.sort((a, b) => (a.name < b.name ? -1 : 1));
}

/**
 * The classes a list of Gradle `--tests` patterns selects, or null when a pattern is
 * not one this planner can resolve by itself. It understands the two shapes
 * select_tests.py emits: a class name, and `<package>.*` (Gradle's `*` also spans
 * dots, so that includes subpackages). Anything else, such as a method filter or a
 * `*Suffix` glob, is left for Gradle to interpret on a single runner.
 */
export function select(classes, filters) {
  if (filters.length === 0) return classes;
  const names = new Set(classes.map((c) => c.name));
  const exact = new Set();
  const prefixes = [];
  for (const filter of filters) {
    if (names.has(filter)) exact.add(filter);
    else if (/^[\w.]+\.\*$/.test(filter)) prefixes.push(filter.slice(0, -1));
    else return null;
  }
  return classes.filter((c) => exact.has(c.name) || prefixes.some((p) => c.name.startsWith(p)));
}

function weight(cls, timings) {
  if (Object.hasOwn(timings, cls.name)) return timings[cls.name];
  return cls.test ? DEFAULT_SECONDS : 0;
}

/**
 * The Gradle `--tests` patterns that run everything in a source file. A class name
 * also selects its `@Nested` classes, but a static nested class with tests of its own
 * is a separate test class to Gradle, hence the second pattern.
 */
export function patterns(className) {
  return [className, `${className}$*`];
}

/**
 * Plans the shards for a run.
 *
 * @returns {{ mode: 'sharded' | 'passthrough', reason: string,
 *             shards: { index: number, total: number, seconds: number, classes: string[], tests: string[] }[] }}
 *   `tests` are the `--tests` arguments for that shard. In `passthrough` mode there is
 *   one shard and they are the caller's own filters; an empty list runs everything.
 */
export function plan({ classes, timings = {}, filters = [], maxShards = MAX_SHARDS, targetSeconds = TARGET_SECONDS }) {
  const selected = select(classes, filters);
  if (selected === null || selected.length === 0) {
    return {
      mode: 'passthrough',
      reason: selected === null ? 'A filter is not a class or package: Gradle resolves it' : 'No class matches the filters',
      shards: [{ index: 1, total: 1, seconds: 0, classes: [], tests: [...filters] }],
    };
  }

  const weighted = selected
    .map((cls) => ({ name: cls.name, seconds: weight(cls, timings) }))
    // Longest first; the name breaks ties so every runner computes the same plan.
    .sort((a, b) => b.seconds - a.seconds || (a.name < b.name ? -1 : 1));
  const totalSeconds = weighted.reduce((sum, c) => sum + c.seconds, 0);
  // Each shard must run at least one test or Gradle fails it for matching nothing.
  const runnable = weighted.filter((c) => c.seconds > 0).length;
  // The shard holding the longest class cannot finish before that class does, so
  // shards lighter than it would add runners without ending the run any sooner.
  const perShard = Math.max(targetSeconds, weighted[0].seconds);
  const count = Math.max(1, Math.min(maxShards, Math.ceil(totalSeconds / perShard), runnable));

  const bins = Array.from({ length: count }, (_, i) => ({ index: i + 1, total: count, seconds: 0, classes: [] }));
  const least = (measure) => bins.reduce((best, bin) => (measure(bin) < measure(best) ? bin : best));
  for (const cls of weighted) {
    // Each class goes to the lightest shard so far. Helpers and classes that are
    // skipped in this profile weigh nothing, so they are dealt out by count instead
    // of all landing on whichever shard happens to be a fraction lighter.
    const bin = cls.seconds > 0 ? least((b) => b.seconds) : least((b) => b.classes.length);
    bin.seconds += cls.seconds;
    bin.classes.push(cls.name);
  }
  for (const bin of bins) {
    bin.classes.sort();
    bin.tests = bin.classes.flatMap(patterns);
    bin.seconds = Math.round(bin.seconds);
  }
  const untimed = selected.filter((cls) => cls.test && !Object.hasOwn(timings, cls.name)).length;
  return {
    mode: 'sharded',
    reason: `${selected.length} classes, about ${Math.round(totalSeconds)} s of tests`
      + (untimed ? `, ${untimed} of them weighed by default (no recorded duration)` : ''),
    shards: bins,
  };
}

/**
 * The plan as the CI job output: `shards` is the job matrix, `tests` the `--tests`
 * arguments of each. The matrix holds only the shard number so that GitHub names the
 * jobs "... (1)", "... (2)" by itself, and a skipped job keeps its plain name.
 */
export function githubPlan(result) {
  const tests = Object.fromEntries(result.shards.map((shard) => [String(shard.index), shard.tests]));
  return { shards: Object.keys(tests), tests };
}

/** Class durations from Gradle's JUnit XML: `{ className: seconds }`. */
export function parseTimings(xmlDocuments) {
  const timings = {};
  for (const xml of xmlDocuments) {
    const suite = /<testsuite\b[^>]*>/.exec(xml)?.[0];
    const name = suite && /\sname="([^"]+)"/.exec(suite)?.[1];
    const time = suite && /\stime="([^"]+)"/.exec(suite)?.[1];
    if (name && time !== undefined && Number.isFinite(Number(time))) {
      timings[name] = Math.round(Number(time) * 10) / 10;
    }
  }
  return Object.fromEntries(Object.entries(timings).sort(([a], [b]) => (a < b ? -1 : 1)));
}

function findReports(dir) {
  return fs.readdirSync(dir, { withFileTypes: true }).flatMap((entry) => {
    const file = path.join(dir, entry.name);
    if (entry.isDirectory()) return findReports(file);
    return /^TEST-.*\.xml$/.test(entry.name) ? [file] : [];
  });
}

function option(args, name, fallback) {
  const at = args.indexOf(name);
  if (at === -1) return fallback;
  if (at + 1 >= args.length) throw new Error(`${name} needs a value`);
  return args[at + 1];
}

function main(argv) {
  const [command, ...args] = argv;
  if (command === 'plan') {
    const filters = JSON.parse(option(args, '--filters', '[]') || '[]');
    if (!Array.isArray(filters) || filters.some((f) => typeof f !== 'string')) {
      throw new Error('--filters must be a JSON array of strings');
    }
    const result = plan({
      classes: listClasses(),
      timings: JSON.parse(fs.readFileSync(TIMINGS_FILE, 'utf8')),
      filters,
      maxShards: Number(option(args, '--max-shards', MAX_SHARDS)),
      targetSeconds: Number(option(args, '--target-seconds', TARGET_SECONDS)),
    });
    const only = option(args, '--shard', '');
    if (only) {
      // Just that shard's Gradle arguments, one per line, for `xargs run.sh --`.
      const shard = result.shards.find((s) => String(s.index) === only);
      if (!shard) throw new Error(`--shard ${only}: this plan has shards 1 to ${result.shards.length}`);
      for (const pattern of shard.tests) console.log(`--tests\n${pattern}`);
      return;
    }
    console.log(`${result.mode}: ${result.reason}`);
    for (const shard of result.shards) {
      const size = result.mode === 'sharded' ? `${shard.classes.length} classes, about ${shard.seconds} s` : shard.tests.join(' ') || 'everything';
      console.log(`  shard ${shard.index}/${shard.total}: ${size}`);
    }
    const output = option(args, '--github-output', '');
    if (output) fs.appendFileSync(output, `plan=${JSON.stringify(githubPlan(result))}\n`);
  } else if (command === 'timings' && args.length > 0) {
    const reports = args.flatMap(findReports);
    const timings = parseTimings(reports.map((file) => fs.readFileSync(file, 'utf8')));
    if (Object.keys(timings).length === 0) throw new Error(`No TEST-*.xml reports under ${args.join(', ')}`);
    fs.writeFileSync(TIMINGS_FILE, `${JSON.stringify(timings, null, 2)}\n`);
    console.log(`Recorded ${Object.keys(timings).length} classes from ${reports.length} reports in ${path.relative(process.cwd(), TIMINGS_FILE)}`);
  } else {
    console.error('usage: shards.mjs plan [--filters <json>] [--max-shards <n>] [--target-seconds <s>] [--shard <n> | --github-output <file>]\n'
      + '       shards.mjs timings <dir with TEST-*.xml>...');
    process.exitCode = 2;
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv.slice(2));
}
