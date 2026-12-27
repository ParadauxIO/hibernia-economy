import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { FIRMS, PLAYERS, parseStored, planBuild, renderFirm, sampleOf } from '../lib/build.mjs';
import { briefHash } from '../lib/captions.mjs';
import { digestOf } from '../lib/store.mjs';
import { ACME, BETA, RIVER, TINY, collectFirms, firmFactsOf, firmWorld } from './firm-world.mjs';
import { ADA, collect, world } from './world.mjs';

const { firms } = collectFirms(firmWorld());

/** What business_wrapped would hold after these firms were built with these stored lines. */
function storedFor(list, captionsOf = () => null, opened = () => false) {
  return new Map(list.map((facts) => {
    const captions = captionsOf(facts);
    const { recap } = renderFirm(facts, parseStored(captions));
    return [facts.firmId, { digest: digestOf(JSON.stringify(facts), JSON.stringify(recap)), captions, opened: opened(facts), excluded: Boolean(facts.excluded) }];
  }));
}
const linesFor = (facts, brief) => JSON.stringify({
  v: 1, model: 'gpt-6-luna', brief: brief ?? briefHash(renderFirm(facts, null).story.brief, true),
  lines: {
    tagline: { text: 'The ledger kept your firm busy.', source: 'model', warnings: [] },
    highlight: { text: '{transactions} transactions crossed the counter.', source: 'model', warnings: [] },
    signoff: { text: 'The counting house salutes your firm.', source: 'model', warnings: [] },
  },
});

describe('planning a build of firm recaps', () => {
  test('an empty edition gets a row for every firm, keyed by firm id', () => {
    const plan = planBuild(firms, new Map(), FIRMS);
    assert.deepEqual(plan.rows.map((row) => row.firmId), [ACME, BETA, RIVER, TINY]);
    assert.deepEqual([plan.stats.created, plan.stats.changed, plan.stats.unchanged, plan.stats.removed], [4, 0, 0, 0]);
    assert.deepEqual([plan.stats.full, plan.stats.short], [3, 1]);
    for (const row of plan.rows) {
      assert.deepEqual(Object.keys(row).sort(), ['captions', 'facts', 'firmId', 'recap']);
      assert.equal(row.captions, null);
      assert.equal(JSON.parse(row.facts).firmId, row.firmId);
      assert.equal(JSON.parse(row.recap).v, 1);
    }
  });

  test('rows that would come out the same are not written again', () => {
    const plan = planBuild(firms, storedFor(firms), FIRMS);
    assert.deepEqual([plan.stats.created, plan.stats.changed, plan.stats.unchanged], [0, 0, 4]);
    assert.deepEqual(plan.rows, []);
  });

  test('a firm whose figures changed is rewritten, and a firm that is no longer eligible is removed', () => {
    const existing = storedFor(firms, () => null, (f) => f.firmId === ACME);
    const moved = firms.filter((f) => f.firmId !== TINY).map((f) => (f.firmId === ACME ? { ...f, txns: f.txns + 1 } : f));
    const plan = planBuild(moved, existing, FIRMS);
    assert.deepEqual(plan.rows.map((row) => row.firmId), [ACME]);
    assert.deepEqual(plan.removed, [TINY]);
    assert.equal(plan.stats.changedAfterOpening, 1);
  });

  test('closing lines written for this story are kept, and lines for a changed story are dropped', () => {
    const acme = firmFactsOf(firms, ACME);
    const kept = planBuild(firms, storedFor(firms, (f) => (f.firmId === ACME ? linesFor(f) : null)), FIRMS);
    assert.deepEqual([kept.stats.linesKept, kept.stats.linesStale, kept.rows.length], [1, 0, 0]);
    const stale = planBuild(firms, storedFor(firms, (f) => (f.firmId === ACME ? linesFor(f, 'old') : null)), FIRMS);
    assert.deepEqual([stale.stats.linesKept, stale.stats.linesStale], [0, 1]);
    assert.equal(stale.rows.find((row) => row.firmId === ACME).captions, null);
    assert.ok(acme);
  });

  test('a firm\'s stored lines are never mistaken for a player\'s hash', () => {
    const facts = firmFactsOf(firms, ACME);
    const forPlayerPrompt = linesFor(facts, briefHash(renderFirm(facts, null).story.brief, false));
    const plan = planBuild(firms, storedFor(firms, (f) => (f.firmId === ACME ? forPlayerPrompt : null)), FIRMS);
    assert.equal(plan.stats.linesStale, 1);
  });

  test('a firm whose recap cannot be built is skipped and named by its id, and the rest are built', () => {
    const broken = { ...firmFactsOf(firms, BETA), season: null };
    const plan = planBuild(firms.map((f) => (f.firmId === BETA ? broken : f)), new Map(), FIRMS);
    assert.deepEqual(plan.failures.map((x) => x.uuid), [BETA]);
    assert.equal(plan.rows.length, 3);
  });

  test('a stored recap that left flows out is not rebuilt without the same --exclude file', () => {
    const existing = new Map([[ACME, { digest: 'x', captions: null, opened: false, excluded: true }]]);
    const plan = planBuild([firmFactsOf(firms, ACME)], existing, FIRMS);
    assert.match(plan.failures[0].reason, /same --exclude file/);
  });

  test('samples spread from the busiest firm to the quietest', () => {
    const { rendered } = planBuild(firms, new Map(), FIRMS);
    assert.deepEqual(sampleOf(rendered, 2).map((s) => s.uuid), [RIVER, TINY]);
    assert.equal(sampleOf(rendered, 4).length, 4);
  });
});

describe('players are planned exactly as before', () => {
  test('the default kind is the players\' and rows keep their shape', () => {
    const { players } = collect(world());
    const plan = planBuild(players, new Map());
    assert.deepEqual(plan.rows, planBuild(players, new Map(), PLAYERS).rows);
    assert.deepEqual(Object.keys(plan.rows[0]).sort(), ['accountId', 'captions', 'facts', 'recap', 'uuid']);
    assert.ok(plan.rows.some((row) => row.uuid === ADA));
  });
});
