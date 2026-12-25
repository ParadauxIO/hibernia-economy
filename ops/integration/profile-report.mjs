#!/usr/bin/env node
// After a non-core live-suite profile, check that the profile's gated test classes
// really ran: each one has a JUnit report with at least one executed test and no
// skipped ones. A mis-spelled environment variable makes JUnit skip a gated class and
// Gradle still reports success; this turns that into a failure (ADT-292).
//
//   node ops/integration/profile-report.mjs <test-results-dir> <TestClassName>...
//
// A class name is the simple class name; a report matches when its suite name is that
// name or ends with `.<name>`.
import fs from 'node:fs';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const attribute = (tag, name) => Number(new RegExp(`\\b${name}="(\\d+)"`).exec(tag)?.[1] ?? 0);

/** Counts from one JUnit XML report: its first <testsuite> element. */
export function parseSuite(xml) {
  const tag = /<testsuite\b[^>]*>/.exec(xml)?.[0];
  if (!tag) return null;
  return {
    name: /\bname="([^"]*)"/.exec(tag)?.[1] ?? '',
    tests: attribute(tag, 'tests'),
    skipped: attribute(tag, 'skipped'),
    failures: attribute(tag, 'failures') + attribute(tag, 'errors'),
  };
}

/** The problems found; an empty list means every class ran with nothing skipped. */
export function checkReports(directory, classNames) {
  const suites = fs.existsSync(directory)
    ? fs.readdirSync(directory).filter((f) => f.endsWith('.xml')).map((f) => parseSuite(fs.readFileSync(path.join(directory, f), 'utf8'))).filter(Boolean)
    : [];
  const problems = [];
  if (classNames.length === 0) problems.push('no test classes were named to check');
  for (const className of classNames) {
    const suite = suites.find((s) => s.name === className || s.name.endsWith(`.${className}`));
    if (!suite) problems.push(`${className}: no test report (the class did not run)`);
    else if (suite.tests === 0) problems.push(`${className}: executed no tests`);
    else if (suite.skipped > 0) problems.push(`${className}: ${suite.skipped} of ${suite.tests} tests were skipped (is its profile variable set?)`);
  }
  return problems;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const [directory, ...classNames] = process.argv.slice(2);
  if (!directory) {
    console.error('usage: profile-report.mjs <test-results-dir> <TestClassName>...');
    process.exit(2);
  }
  const problems = checkReports(directory, classNames);
  for (const problem of problems) console.error(`profile check failed: ${problem}`);
  if (problems.length) process.exit(1);
  console.log(`profile check: ${classNames.join(', ')} ran with nothing skipped`);
}
