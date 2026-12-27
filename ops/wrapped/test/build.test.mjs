import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { parseStored, planBuild, renderPlayer, sampleOf } from '../lib/build.mjs';
import { briefHash } from '../lib/captions.mjs';
import { digestOf } from '../lib/store.mjs';
import { ADA, BRAM, CLEO, collect, factsOf, world } from './world.mjs';

const { players } = collect(world());

/** What the table would hold after these players were built with these stored lines. */
function storedFor(list, captionsOf = () => null, opened = () => false, excluded = (facts) => Boolean(facts.excluded)) {
  return new Map(list.map((facts) => {
    const captions = captionsOf(facts);
    const { recap } = renderPlayer(facts, parseStored(captions));
    return [facts.uuid, { digest: digestOf(JSON.stringify(facts), JSON.stringify(recap)), captions, opened: opened(facts), excluded: excluded(facts) }];
  }));
}
const linesFor = (facts, brief) => JSON.stringify({
  v: 1, model: 'gpt-6-luna', brief: brief ?? briefHash(renderPlayer(facts, null).story.brief),
  lines: {
    tagline: { text: 'The ledger kept you busy.', source: 'model', warnings: [] },
    highlight: { text: '{money_in} came your way.', source: 'model', warnings: [] },
    signoff: { text: 'The counting house salutes you.', source: 'model', warnings: [] },
  },
});

describe('planning a build', () => {
  test('an empty edition gets a row for every player', () => {
    const plan = planBuild(players, new Map());
    assert.deepEqual(plan.rows.map((row) => row.uuid), players.map((p) => p.uuid));
    assert.deepEqual([plan.stats.created, plan.stats.changed, plan.stats.unchanged, plan.stats.removed], [5, 0, 0, 0]);
    assert.deepEqual([plan.stats.full, plan.stats.short], [2, 3].reverse());
    for (const row of plan.rows) {
      assert.equal(row.captions, null);
      assert.equal(row.accountId, JSON.parse(row.facts).accountId);
      assert.equal(JSON.parse(row.recap).v, 1);
    }
  });

  test('rows that would come out the same are not written again', () => {
    const plan = planBuild(players, storedFor(players));
    assert.deepEqual(plan.rows, []);
    assert.equal(plan.stats.unchanged, 5);
  });

  test('a player whose figures moved is rewritten, and it is noted when they had already opened it', () => {
    const before = storedFor(players, () => null, (facts) => facts.uuid === ADA);
    const moved = players.map((facts) => (facts.uuid === ADA ? { ...facts, txns: facts.txns + 1 } : facts));
    const plan = planBuild(moved, before);
    assert.deepEqual(plan.rows.map((row) => row.uuid), [ADA]);
    assert.deepEqual([plan.stats.changed, plan.stats.unchanged, plan.stats.changedAfterOpening], [1, 4, 1]);
  });

  test('a stored player who is no longer among the players is removed', () => {
    const plan = planBuild(players.filter((facts) => facts.uuid !== CLEO), storedFor(players));
    assert.deepEqual(plan.removed, [CLEO]);
    assert.equal(plan.stats.removed, 1);
  });

  test('closing lines written for this story are kept, byte for byte', () => {
    const before = storedFor(players, (facts) => (facts.uuid === BRAM ? linesFor(facts) : null));
    const plan = planBuild(players, before);
    assert.deepEqual(plan.rows, []);
    assert.deepEqual([plan.stats.linesKept, plan.stats.linesStale, plan.stats.fromModel], [1, 0, 1]);
    // When the row has to be written anyway, the lines go back exactly as they were.
    const moved = players.map((facts) => (facts.uuid === BRAM ? { ...facts, txns: facts.txns + 1 } : facts));
    assert.equal(planBuild(moved, before).rows[0].captions, before.get(BRAM).captions);
  });

  test('closing lines written for a different story are dropped, which queues the player for new ones', () => {
    const before = storedFor(players, (facts) => (facts.uuid === BRAM ? linesFor(facts, 'feedfacefeedface') : null));
    const plan = planBuild(players, before);
    assert.deepEqual(plan.rows.map((row) => [row.uuid, row.captions]), [[BRAM, null]]);
    assert.deepEqual([plan.stats.linesKept, plan.stats.linesStale], [0, 1]);
  });

  test('stored lines that cannot be read are treated as stale, not as a reason to stop', () => {
    const before = storedFor(players);
    before.get(BRAM).captions = '{"v":1,';
    const plan = planBuild(players, before);
    assert.deepEqual(plan.rows.map((row) => [row.uuid, row.captions]), [[BRAM, null]]);
  });

  test('a player whose recap cannot be built is skipped and reported, and costs nobody else theirs', () => {
    const before = storedFor(players);
    // Figures no version of this script writes: there is nothing to tell the money-in screen from.
    const broken = players.map((facts) => (facts.uuid === BRAM ? { ...facts, in: null } : facts));
    const plan = planBuild(broken, before);
    assert.deepEqual(plan.failures.map((failure) => failure.uuid), [BRAM]);
    assert.match(plan.failures[0].reason, /\S/);
    assert.deepEqual([plan.stats.failed, plan.stats.recaps, plan.stats.unchanged], [1, 4, 4]);
    // What is stored for them stays: not rewritten, and not removed as if they had left.
    assert.deepEqual(plan.rows, []);
    assert.deepEqual(plan.removed, []);
    assert.equal(plan.rendered.some((r) => r.uuid === BRAM), false);
  });

  test('a build with nothing wrong reports no failures', () => {
    const plan = planBuild(players, new Map());
    assert.deepEqual(plan.failures, []);
    assert.equal(plan.stats.failed, 0);
    assert.equal(plan.stats.recaps, 5);
  });

  test('counts personas, most common first', () => {
    const { personas } = planBuild(players, new Map()).stats;
    assert.deepEqual(personas, [['The Minimalist', 2], ['Market Mogul', 1], ['Model Employee', 1], ['New Arrival', 1]]);
  });
});

describe('flows left out of a recap', () => {
  const left = (facts) => (facts.uuid === BRAM ? { ...facts, excluded: { flows: 1 } } : facts);

  test('a stored recap that left flows out is a failure when the new build does not, and the row is not touched', () => {
    const before = storedFor(players.map(left));
    const plan = planBuild(players, before);
    assert.deepEqual(plan.failures, [{ uuid: BRAM, reason: 'stored recap left flows out; run again with the same --exclude file' }]);
    assert.equal(plan.stats.failed, 1);
    assert.deepEqual(plan.rows, []);
    assert.deepEqual(plan.removed, [], 'not removed as if the player had left');
    assert.equal(plan.rendered.some((r) => r.uuid === BRAM), false);
  });

  test('the same exclusions both times is an ordinary build', () => {
    const excluding = players.map(left);
    const plan = planBuild(excluding, storedFor(excluding));
    assert.deepEqual(plan.failures, []);
    assert.deepEqual(plan.rows, []);
    assert.equal(plan.stats.unchanged, 5);
  });

  test('a first exclusion on a recap stored without one just rewrites it', () => {
    const plan = planBuild(players.map(left), storedFor(players));
    assert.deepEqual(plan.failures, []);
    assert.deepEqual(plan.rows.map((row) => row.uuid), [BRAM]);
    assert.deepEqual(JSON.parse(plan.rows[0].facts).excluded, { flows: 1 });
  });

  test('a player dropped from the cohort is still removed, whatever was stored for them', () => {
    const plan = planBuild(players.filter((facts) => facts.uuid !== BRAM), storedFor(players.map(left)));
    assert.deepEqual(plan.removed, [BRAM]);
    assert.deepEqual(plan.failures, []);
  });
});

describe('sampling', () => {
  const rendered = planBuild(players, new Map()).rendered;

  test('spreads from the busiest player to the quietest', () => {
    assert.deepEqual(sampleOf(rendered, 2).map((r) => r.name), ['Bram', 'Edge']);
    assert.deepEqual(sampleOf(rendered, 3).map((r) => r.name), ['Bram', 'Shop', 'Edge']);
    assert.deepEqual(sampleOf(rendered, 1).map((r) => r.name), ['Bram']);
  });

  test('gives everything when asked for more than there is, and nothing when asked for none', () => {
    assert.equal(sampleOf(rendered, 50).length, 5);
    assert.deepEqual(sampleOf(rendered, 0), []);
    assert.deepEqual(sampleOf([], 3), []);
  });
});

test('one player\'s rendering reads the season from their own figures', () => {
  const { story, recap } = renderPlayer(factsOf(players, ADA), null);
  assert.equal(story.p.season.until, '2026-12-20');
  assert.equal(recap.screens[0].title, 'Your 2026 Wrapped');
});
