// The firm counterpart of contract.test.mjs. The recap format is the same v1 as
// the players', shared with a plugin written in Java that cannot import this
// code, so the two meet in a file: real firm recaps built from the fixture. This
// test keeps the file equal to what the script produces today, and the Business
// plugin's own test parses and renders every recap in it.
//
//   WRAPPED_UPDATE_SAMPLES=1 node --test ops/wrapped/test/firm-contract.test.mjs
import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { describe, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { renderFirm } from '../lib/build.mjs';
import { mockAsk, namesIn, writeLines } from '../lib/captions.mjs';
import { LIMITS, RECAP_VERSION, STYLES, recapProblem } from '../lib/recap.mjs';
import { ACME, collectFirms, firmFactsOf, firmWorld, plainFirm } from './firm-world.mjs';

const SAMPLES = fileURLToPath(new URL('../../../business/src/test/resources/wrapped/firm-recap-samples.json', import.meta.url));

/** Every fixture recap with the fixed closing lines, one whose lines came from a model, and one with a name as long as a name can be. */
async function samples() {
  const { firms } = collectFirms(firmWorld());
  const list = firms.map((facts) => {
    const { recap, story } = renderFirm(facts, null);
    return { name: `${facts.name}: ${story.p.thin ? 'short' : 'full'} recap, ${story.who.title}, fixed closing lines`, recap };
  });

  const facts = firmFactsOf(firms, ACME);
  const { story } = renderFirm(facts, null);
  const written = await writeLines(story, namesIn(facts), { model: 'stand-in', effort: 'low', ask: mockAsk(story, 2) });
  const withLines = renderFirm(facts, written.captions);
  assert.equal(withLines.fromModel, 3, 'the stand-in lines were all accepted');
  list.push({ name: `${facts.name}: full recap, closing lines from a model`, recap: withLines.recap });

  const long = plainFirm({ name: `${'Long '.repeat(40)}Firm`, partners: 30, payer: { name: 'Y'.repeat(120), kind: 'PERSONAL' } });
  list.push({ name: 'a firm with a very long name: full recap, fixed closing lines', recap: renderFirm(long, null).recap });
  return list;
}

function serialise(list) {
  const screen = (s) => `        {"title":${JSON.stringify(s.title)},"lines":[\n${s.lines.map((line) => `          ${JSON.stringify(line)}`).join(',\n')}\n        ]}`;
  const sample = (s) => `    {\n      "name": ${JSON.stringify(s.name)},\n      "recap": {"v":${s.recap.v},"screens":[\n${s.recap.screens.map(screen).join(',\n')}\n      ]}\n    }`;
  return [
    '{',
    '  "about": "Real firm recaps from ops/wrapped, built from its test fixture. Written by ops/wrapped/test/firm-contract.test.mjs. Same format v1 as the players\' recaps. Do not edit by hand.",',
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

describe('the firm recap format shared with the Business plugin', () => {
  test('the samples the plugin is tested against are what this script produces', async () => {
    const expected = serialise(await samples());
    if (process.env.WRAPPED_UPDATE_SAMPLES === '1') writeFileSync(SAMPLES, expected);
    assert.equal(readFileSync(SAMPLES, 'utf8'), expected,
      'A firm recap, or the format itself, has changed. Rewrite the samples with WRAPPED_UPDATE_SAMPLES=1 and run the Business tests: the plugin has to read the new ones.');
  });

  test('the samples are valid, and between them use every style and both lengths of recap', async () => {
    const list = await samples();
    assert.deepEqual(JSON.parse(serialise(list)).samples, list, 'the file layout loses nothing');
    for (const sample of list) assert.equal(recapProblem(sample.recap), null, sample.name);

    const used = new Set(list.flatMap((s) => s.recap.screens.flatMap((screen) => screen.lines.flat().map((segment) => segment.s))));
    assert.deepEqual([...used].filter(Boolean).sort(), [...STYLES].sort());
    assert.ok(used.has(undefined), 'plain segments too');
    const lengths = new Set(list.map((s) => s.recap.screens.length));
    assert.ok(lengths.has(2) && lengths.has(7), 'a short recap and a full one');
    assert.ok(list.some((s) => s.recap.screens.at(-1).lines.at(-1)[0].t === 'Closing lines written by AI from your firm\'s totals.'), 'one says a model wrote its lines');
  });

  test('it is the same format as the players\': same version, limits and styles', async () => {
    const players = JSON.parse(readFileSync(fileURLToPath(new URL('../../../treasury/src/test/resources/wrapped/recap-samples.json', import.meta.url)), 'utf8'));
    const firms = JSON.parse(serialise(await samples()));
    assert.deepEqual([firms.version, firms.limits, firms.styles], [players.version, players.limits, players.styles]);
  });
});
