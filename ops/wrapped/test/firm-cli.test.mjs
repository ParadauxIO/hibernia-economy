import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { parseArgs, runBuild, runCaptions, runShow, runStatus } from '../wrapped.mjs';

const TODAY = '2026-12-27';
const parse = (...args) => parseArgs(args, TODAY);

describe('arguments for firms', () => {
  test('--firms is a build and captions option, off unless given', () => {
    assert.equal('firms' in parse('build'), false, 'the player options are unchanged');
    assert.equal(parse('build', '--firms').firms, true);
    assert.equal(parse('captions', '--firms', '--mock').firms, true);
    assert.equal('firms' in parse('captions'), false);
    for (const command of ['status', 'show']) assert.throws(() => parse(command, 'Ada', '--firms'), (e) => e.usage === true && /--firms does not apply/.test(e.message));
  });

  test('a firm build reads the same season options as a player build', () => {
    assert.deepEqual(parse('build', '--firms', '--apply', '--sample', '3', '--full-story-days', '10'), {
      command: 'build', firms: true, until: '2026-12-26', from: '2026-01-01', eligibleDays: 90, fullStoryDays: 10,
      apply: true, allowEnabled: false, sample: 3, allowPrune: false, pauseMs: 50,
    });
  });

  test('show --firm takes a name or an id, and no player', () => {
    assert.deepEqual(parse('show', '--firm', 'Acme Goods'), { command: 'show', edition: null, firm: 'Acme Goods', firms: true, json: false });
    assert.deepEqual(parse('show', '--firm', '801', '--json', '--edition', '2026'), { command: 'show', edition: 2026, firm: '801', firms: true, json: true });
    assert.throws(() => parse('show', 'Ada', '--firm', 'Acme'), (e) => e.usage === true && /takes the firm as its value/.test(e.message));
    assert.throws(() => parse('show', '--firm', '  '), (e) => e.usage === true && /needs a firm name or id/.test(e.message));
    assert.throws(() => parse('show'), (e) => e.usage === true && /--firm <firm>/.test(e.message));
    assert.deepEqual(parse('show', 'Ada'), { command: 'show', edition: null, player: 'Ada', json: false });
  });
});

/**
 * A connection with the two tables present and the two flags set as given. It
 * stops at the first statement after the flag check, which is all these tests
 * are about.
 */
function flagged(flags) {
  const asked = [];
  const connection = {
    asked,
    query: async (sql, params) => {
      if (sql.includes('information_schema.tables')) return [[{ 1: 1 }]];
      if (sql.includes('FROM feature_flags')) {
        asked.push(params[0]);
        return [[{ enabled: flags[params[0]] ? 1 : 0 }]];
      }
      throw new Error('STOPPED AFTER THE FLAG CHECK');
    },
  };
  return connection;
}
const STOPPED = /STOPPED AFTER THE FLAG CHECK/;

describe('which flag a write is checked against', () => {
  test('a firm build ignores treasury.wrapped being on, and reads business.wrapped', async () => {
    const connection = flagged({ 'treasury.wrapped': true, 'business.wrapped': false });
    await assert.rejects(runBuild(connection, parse('build', '--firms', '--apply'), () => {}), STOPPED);
    assert.deepEqual(connection.asked, ['business.wrapped']);
  });

  test('a firm build is refused while business.wrapped is on, unless --allow-enabled', async () => {
    const connection = flagged({ 'business.wrapped': true });
    await assert.rejects(runBuild(connection, parse('build', '--firms', '--apply'), () => {}), /The business\.wrapped flag is switched on/);
    await assert.rejects(runBuild(connection, parse('build', '--firms', '--apply', '--allow-enabled'), () => {}), STOPPED);
  });

  test('a dry run is never refused', async () => {
    await assert.rejects(runBuild(flagged({ 'business.wrapped': true }), parse('build', '--firms'), () => {}), STOPPED);
  });

  test('a player build is refused by treasury.wrapped and not by business.wrapped', async () => {
    await assert.rejects(runBuild(flagged({ 'treasury.wrapped': true }), parse('build', '--apply'), () => {}), /The treasury\.wrapped flag is switched on/);
    const connection = flagged({ 'treasury.wrapped': false, 'business.wrapped': true });
    await assert.rejects(runBuild(connection, parse('build', '--apply'), () => {}), STOPPED);
    assert.deepEqual(connection.asked, ['treasury.wrapped']);
  });

  test('captions --apply follows the same rule for firms', async () => {
    await assert.rejects(runCaptions(flagged({ 'business.wrapped': true }), parse('captions', '--firms', '--apply'), () => {}), /The business\.wrapped flag is switched on/);
    const connection = flagged({ 'treasury.wrapped': true });
    await assert.rejects(runCaptions(connection, parse('captions', '--firms', '--apply'), () => {}), STOPPED);
    assert.deepEqual(connection.asked, ['business.wrapped']);
  });
});

describe('without the business table', () => {
  const answering = (rows) => ({ query: async () => [rows] });

  test('every firm command says migration V78 is missing', async () => {
    const none = answering([]);
    await assert.rejects(runBuild(none, parse('build', '--firms'), () => {}), /business_wrapped table is missing.*V78/);
    await assert.rejects(runCaptions(none, parse('captions', '--firms'), () => {}), /migration V78 has not been applied/);
    await assert.rejects(runShow(none, parse('show', '--firm', 'Acme'), () => {}), /migration V78 has not been applied/);
  });

  test('status reports both tables and both flags', async () => {
    const lines = [];
    const status = await runStatus(answering([]), parse('status'), (line) => lines.push(line));
    assert.equal(status.present, false);
    assert.equal(status.business.present, false);
    assert.ok(lines.some((line) => line.includes('Table treasury_wrapped: missing')));
    assert.ok(lines.some((line) => line.includes('Table business_wrapped: missing (migration V78 has not been applied)')));
    assert.ok(lines.some((line) => line.startsWith('Flag business.wrapped:')));
  });
});
