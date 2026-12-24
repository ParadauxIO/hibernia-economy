// The recap format is shared with the Treasury plugin, which is written in Java
// and cannot import this code. So the two meet in a file: real recaps built from
// the fixture, with the limits and styles this script works to. This test keeps
// the file equal to what the script produces today, and the plugin's own test
// (WrappedRecapContractTest) parses and renders every recap in it.
//
// A change here that alters a recap fails this test until the file is rewritten:
//
//   WRAPPED_UPDATE_SAMPLES=1 node --test ops/wrapped/test/contract.test.mjs
//
// and the rewritten file then has to get past the plugin's parser.
import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { describe, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { renderPlayer } from '../lib/build.mjs';
import { mockAsk, namesIn, writeLines } from '../lib/captions.mjs';
import { LIMITS, RECAP_VERSION, STYLES, recapProblem } from '../lib/recap.mjs';
import { BRAM, collect, factsOf, world } from './world.mjs';

const SAMPLES = fileURLToPath(new URL('../../../treasury/src/test/resources/wrapped/recap-samples.json', import.meta.url));

/** Every fixture recap with the fixed closing lines, and one whose lines came from a model. */
async function samples() {
  const { players } = collect(world());
  const list = players.map((facts) => {
    const { recap, story } = renderPlayer(facts, null);
    return { name: `${facts.name}: ${story.p.thin ? 'short' : 'full'} recap, fixed closing lines`, recap };
  });

  const facts = factsOf(players, BRAM);
  const { story } = renderPlayer(facts, null);
  // The stand-in for the model writes lines that pass every check at this index.
  const written = await writeLines(story, namesIn(facts), { model: 'stand-in', effort: 'low', ask: mockAsk(story, 2) });
  const withLines = renderPlayer(facts, written.captions);
  assert.equal(withLines.fromModel, 3, 'the stand-in lines were all accepted');
  list.push({ name: `${facts.name}: full recap, closing lines from a model`, recap: withLines.recap });
  return list;
}

/** One row of the file for each line of a recap, so a change to the wording reads as a change to that line. */
function serialise(list) {
  const screen = (s) => `        {"title":${JSON.stringify(s.title)},"lines":[\n${s.lines.map((line) => `          ${JSON.stringify(line)}`).join(',\n')}\n        ]}`;
  const sample = (s) => `    {\n      "name": ${JSON.stringify(s.name)},\n      "recap": {"v":${s.recap.v},"screens":[\n${s.recap.screens.map(screen).join(',\n')}\n      ]}\n    }`;
  return [
    '{',
    '  "about": "Real recaps from ops/wrapped, built from its test fixture. Written by ops/wrapped/test/contract.test.mjs, read by WrappedRecapContractTest. Do not edit by hand.",',
    `  "version": ${RECAP_VERSION},`,
    `  "limits": ${JSON.stringify(LIMITS)},`,
    `  "styles": ${JSON.stringify([...STYLES].sort())},`,
    '  "samples": [',
    list.map(sample).join(',\n'),
    '  ]',
    '}',
    '',
  ].join('\n');
}

describe('the recap format shared with the plugin', () => {
  test('the samples the plugin is tested against are what this script produces', async () => {
    const expected = serialise(await samples());
    if (process.env.WRAPPED_UPDATE_SAMPLES === '1') writeFileSync(SAMPLES, expected);
    assert.equal(readFileSync(SAMPLES, 'utf8'), expected,
      'A recap, or the format itself, has changed. Rewrite the samples with WRAPPED_UPDATE_SAMPLES=1 and run the Treasury tests: the plugin has to read the new ones.');
  });

  test('the samples are valid, and between them use every style and both lengths of recap', async () => {
    const list = await samples();
    assert.deepEqual(JSON.parse(serialise(list)).samples, list, 'the file layout loses nothing');
    for (const sample of list) assert.equal(recapProblem(sample.recap), null, sample.name);

    const used = new Set(list.flatMap((s) => s.recap.screens.flatMap((screen) => screen.lines.flat().map((segment) => segment.s))));
    assert.deepEqual([...used].filter(Boolean).sort(), [...STYLES].sort());
    assert.ok(used.has(undefined), 'plain segments too');
    const lengths = new Set(list.map((s) => s.recap.screens.length));
    assert.ok(lengths.has(2) && lengths.has(6), 'a short recap and a full one');
    assert.ok(list.some((s) => s.recap.screens.at(-1).lines.at(-1)[0].t === 'Closing lines written by AI from your totals.'), 'one says a model wrote its lines');
  });
});
