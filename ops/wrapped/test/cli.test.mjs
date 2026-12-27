import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, describe, test } from 'node:test';
import { unmatchedProblem } from '../lib/exclude.mjs';
import { settleSeason } from '../lib/source.mjs';
import { parseArgs, runBuild, runCaptions, runShow, runStatus } from '../wrapped.mjs';

const TODAY = '2026-12-25';
const parse = (...args) => parseArgs(args, TODAY);

describe('arguments', () => {
  test('a build defaults to the year up to yesterday, and writes nothing', () => {
    assert.deepEqual(parse('build'), {
      command: 'build', until: '2026-12-24', from: '2026-01-01', eligibleDays: 90, fullStoryDays: 7,
      apply: false, allowEnabled: false, sample: 0, allowPrune: false, pauseMs: 50,
    });
  });

  test('on New Year\'s Day the default season is the year that just ended', () => {
    const options = parseArgs(['build'], '2027-01-01');
    assert.deepEqual([options.from, options.until], ['2026-01-01', '2026-12-31']);
  });

  test('every option is read', () => {
    assert.deepEqual(parse('build', '--from', '2026-03-01', '--until', '2026-12-20', '--eligible-days', '60', '--full-story-days', '10', '--apply',
      '--allow-enabled', '--allow-prune', '--pause-ms', '0', '--sample', '5'), {
      command: 'build', until: '2026-12-20', from: '2026-03-01', eligibleDays: 60, fullStoryDays: 10,
      apply: true, allowEnabled: true, sample: 5, allowPrune: true, pauseMs: 0,
    });
    assert.deepEqual(parse('captions', '--edition', '2026', '--model', 'gpt-6-terra', '--effort', 'medium', '--limit', '20', '--concurrency', '8', '--apply'), {
      command: 'captions', apply: true, allowEnabled: false, sample: 0, edition: 2026, model: 'gpt-6-terra', effort: 'medium', limit: 20, concurrency: 8, mock: false,
    });
    assert.deepEqual(parse('captions'), {
      command: 'captions', apply: false, allowEnabled: false, sample: 0, edition: null, model: 'gpt-6-luna', effort: 'low', limit: null, concurrency: 4, mock: false,
    });
    assert.deepEqual(parse('show', 'Ada', '--json'), { command: 'show', edition: null, player: 'Ada', json: true });
    assert.deepEqual(parse('--help'), { command: 'help' });
  });

  const refused = [
    [[], /A command is required/],
    [['rebuild'], /Unknown command: rebuild/],
    [['build', '--until', '2026-12-25'], /must be a complete day: 2026-12-24/],
    [['build', '--until', '2026-02-30'], /--until must be a day written as YYYY-MM-DD/],
    [['build', '--from', '2026-12-25', '--until', '2026-12-24'], /--from must not be after --until/],
    [['build', '--from', '2025-06-01', '--until', '2026-06-01'], /same year/],
    [['build', '--eligible-days', '0'], /--eligible-days must be a whole number from 1 to 3660/],
    [['build', '--eligible-days', 'ninety'], /--eligible-days must be a whole number/],
    [['build', '--limit', '5'], /--limit does not apply to build/],
    [['status', '--apply'], /--apply does not apply to status/],
    [['build', '--force'], /Unknown option '--force'/],
    [['build', 'everything'], /build takes no arguments/],
    [['captions', '--mock', '--apply'], /A mock run never writes/],
    [['captions', '--concurrency', '99'], /--concurrency must be a whole number from 1 to 16/],
    [['captions', '--model', 'gpt 6; rm'], /not a plausible value/],
    [['show'], /show takes one player/],
    [['show', 'Ada', 'Bram'], /show takes one player/],
  ];
  for (const [args, expected] of refused) {
    test(`refuses: ${args.join(' ') || '(nothing)'}`, () => {
      assert.throws(() => parse(...args), (error) => error.usage === true && expected.test(error.message));
    });
  }
});

describe('--exclude', () => {
  const dir = mkdtempSync(join(tmpdir(), 'wrapped-exclude-'));
  after(() => rmSync(dir, { recursive: true, force: true }));
  let n = 0;
  const file = (content) => {
    const path = join(dir, `list-${n += 1}.json`);
    writeFileSync(path, typeof content === 'string' ? content : JSON.stringify(content));
    return path;
  };
  const entry = (extra = {}) => ({ account: 12345, day: '2026-05-03', plugin: 'examplejobs', ...extra });

  test('a valid file is read, and the reason is not carried any further', () => {
    const options = parse('build', '--exclude', file([entry({ reason: 'paid in error' }), entry({ day: '2026-05-04' })]));
    assert.deepEqual(options.exclusions, [{ account: 12345, day: '2026-05-03', plugin: 'examplejobs' }, { account: 12345, day: '2026-05-04', plugin: 'examplejobs' }]);
    assert.equal(JSON.stringify(options).includes('paid in error'), false);
    assert.deepEqual(parse('build', '--exclude', file([])).exclusions, []);
    assert.equal('exclusions' in parse('build'), false);
  });

  const refused = [
    ['bad JSON', '{ not json', /--exclude: the file is not valid JSON/],
    ['not an array', { account: 1 }, /must be a JSON array/],
    ['an entry that is not an object', [7], /entry 1 must be an object/],
    ['a bad day', [entry({ day: '2026-02-30' })], /entry 1: day must be written as YYYY-MM-DD/],
    ['a day that is not text', [entry({ day: 20260503 })], /day must be written/],
    ['an unknown key', [entry(), entry({ day: '2026-05-04', amount: 5 })], /entry 2 has a key that is not allowed: "amount"/],
    ['an account that is not an integer', [entry({ account: '12345' })], /account must be a whole account id/],
    ['a fractional account', [entry({ account: 1.5 })], /account must be a whole account id/],
    ['an empty plugin', [entry({ plugin: '  ' })], /plugin must be a non-empty string/],
    ['a missing plugin', [{ account: 1, day: '2026-05-03' }], /plugin must be a non-empty string/],
    ['a reason that is not text', [entry({ reason: 5 })], /reason must be text/],
    ['a duplicate', [entry({ reason: 'a' }), entry({ reason: 'b' })], /entry 2 repeats an earlier entry/],
  ];
  for (const [name, content, expected] of refused) {
    test(`refuses ${name}`, () => {
      assert.throws(() => parse('build', '--exclude', file(content)), (error) => error.usage === true && expected.test(error.message));
    });
  }

  test('refuses a file that is not there, without echoing anything from it', () => {
    assert.throws(() => parse('build', '--exclude', join(dir, 'missing.json')), (error) => error.usage === true && /cannot be read \(ENOENT\)/.test(error.message));
  });

  test('is a build option only', () => {
    assert.throws(() => parse('captions', '--exclude', file([])), (error) => error.usage === true && /--exclude does not apply to captions/.test(error.message));
  });

  test('an entry that matched nothing is named by position, account, day and plugin, and never by its reason', () => {
    const list = [entry({ reason: 'secret words' }), entry({ day: '2026-05-04', reason: 'more secret words' })];
    const problem = unmatchedProblem(list, [true, false]);
    assert.match(problem, /entry 2: account 12345, day 2026-05-04, plugin "examplejobs"/);
    assert.doesNotMatch(problem, /entry 1|secret/);
    assert.equal(unmatchedProblem(list, [true, true]), null);
  });
});

describe('where a season starts', () => {
  const coverage = (from, to, complete = true) => new Map(['account_day', 'pair_month'].map((job) => [job, { from, to, complete }]));

  test('on the day asked for when the rollups reach back that far', () => {
    assert.deepEqual(settleSeason({ from: '2026-03-01', until: '2026-12-20' }, coverage('2026-01-06', '2026-12-24')), { from: '2026-03-01' });
    assert.deepEqual(settleSeason({ from: '2026-01-06', until: '2026-12-24' }, coverage('2026-01-06', '2026-12-24')), { from: '2026-01-06' }, 'covered to the day at both ends');
  });

  test('where the ledger starts when that is later and its history is complete', () => {
    assert.deepEqual(settleSeason({ from: '2026-01-01', until: '2026-12-20' }, coverage('2026-01-06', '2026-12-24')), { from: '2026-01-06' });
  });

  test('nowhere while the rollups are still backfilling, or do not reach the last day, or do not exist', () => {
    assert.throws(() => settleSeason({ from: '2026-01-01', until: '2026-12-20' }, coverage('2026-06-01', '2026-12-24', false)), /still backfilling/);
    assert.throws(() => settleSeason({ from: '2026-01-01', until: '2026-12-20' }, coverage('2026-01-06', '2026-12-19')), /only reaches 2026-12-19/);
    assert.throws(() => settleSeason({ from: '2026-01-01', until: '2026-12-20' }, new Map()), /has no coverage yet/);
    assert.throws(() => settleSeason({ from: '2026-01-01', until: '2026-03-01' }, coverage('2026-04-01', '2026-12-24')), /would start \(2026-04-01\) after it ends/);
  });

  test('at the later start when the two rollups disagree', () => {
    const uneven = new Map([['account_day', { from: '2026-01-06', to: '2026-12-24', complete: true }], ['pair_month', { from: '2026-02-01', to: '2026-12-24', complete: true }]]);
    assert.deepEqual(settleSeason({ from: '2026-01-01', until: '2026-12-20' }, uneven), { from: '2026-02-01' });
  });
});

describe('without a usable database', () => {
  /** A connection that answers every statement the same way. */
  const answering = (rows) => ({ query: async () => [rows] });
  const failing = (error) => ({ query: async () => { throw error; } });

  test('every command that needs the table says the migration is missing', async () => {
    const none = answering([]);
    await assert.rejects(runBuild(none, parse('build'), () => {}), /migration V68 has not been applied/);
    await assert.rejects(runCaptions(none, parse('captions'), () => {}), /migration V68 has not been applied/);
    await assert.rejects(runShow(none, parse('show', 'Ada'), () => {}), /migration V68 has not been applied/);
  });

  test('status reports the missing table instead of failing', async () => {
    const lines = [];
    const status = await runStatus(answering([]), parse('status'), (line) => lines.push(line));
    assert.equal(status.present, false);
    assert.ok(lines.some((line) => line.includes('missing (migration V68 has not been applied)')));
    assert.ok(lines.some((line) => line.startsWith('A build cannot run yet:')));
  });

  test('a database error is reported by its code and never by its message', async () => {
    const denied = Object.assign(new Error("Access denied for user 'wrapped'@'10.0.0.7' (using password: YES)"), { code: 'ER_ACCESS_DENIED_ERROR', errno: 1045 });
    await assert.rejects(runBuild(failing(denied), parse('build'), () => {}), (error) => {
      assert.equal(error.message, 'Database error (ER_ACCESS_DENIED_ERROR) while checking for the table.');
      return true;
    });
  });

  test('a mistake in the script itself is not dressed up as a database error', async () => {
    const bug = new TypeError('rows is not iterable');
    await assert.rejects(runBuild(failing(bug), parse('build'), () => {}), (error) => error === bug);
  });
});
