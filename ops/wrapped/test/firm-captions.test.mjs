import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { renderFirm } from '../lib/build.mjs';
import {
  DEVELOPER_PROMPT, SLOT_NAMES, assertSafeToSend, briefHash, checkedTemplates, feedbackFor, linesToShow, mockAsk, namesIn, promptOf, requestBody, validateLine, writeLines,
} from '../lib/captions.mjs';
import { FIRM_EXAMPLES, FIRM_PROMPT } from '../lib/firm-captions.mjs';
import { buildFirmStory } from '../lib/firm-story.mjs';
import { buildStory } from '../lib/story.mjs';
import { ACME, RIVER, SEASON, collectFirms, firmFactsOf, firmWorld, plainFirm } from './firm-world.mjs';
import { plainFacts } from './world.mjs';

const { firms } = collectFirms(firmWorld());
const shopStory = buildFirmStory(plainFirm({ shop: { ownTrades: 40, ownSales: 4000, customers: 9 }, in: { total: 5000, players: 4000 } }), SEASON);
const bareStory = buildFirmStory(plainFirm(), SEASON);
const bank = buildFirmStory(firmFactsOf(firms, RIVER), SEASON);
const check = (story, text, slot = 'highlight') => validateLine(slot, text, story.ph, { firm: story, title: story.who.title, names: [] });

describe('the prompt', () => {
  test('is written for firms: it never talks about "a player" or "the player"', () => {
    assert.doesNotMatch(FIRM_PROMPT, /\b(the|a|one) player\b(?!-)/i);
    assert.match(FIRM_PROMPT, /your firm/);
    assert.notEqual(FIRM_PROMPT, DEVELOPER_PROMPT);
    assert.equal(promptOf(shopStory), FIRM_PROMPT);
    assert.equal(promptOf(buildStory(plainFacts(), SEASON)), DEVELOPER_PROMPT);
  });

  test('a firm\'s request carries the firm prompt, and nothing in it is identifying', () => {
    const body = requestBody('m', 'low', shopStory.brief, undefined, promptOf(shopStory));
    assert.equal(body.input[0].content, FIRM_PROMPT);
    assert.doesNotThrow(() => assertSafeToSend(body, ['Quill & Co']));
  });

  test('the same brief hashes differently for a firm and a player, so lines are never mistaken for each other\'s', () => {
    assert.notEqual(briefHash(shopStory.brief, true), briefHash(shopStory.brief, false));
  });
});

describe('the fixed lines', () => {
  test('every firm persona has valid fixed lines, for a firm with and without the figures they could quote', () => {
    for (const story of [shopStory, bareStory, bank, ...firms.map((f) => buildFirmStory(f, SEASON))]) {
      const lines = checkedTemplates(story);
      assert.deepEqual(Object.keys(lines), SLOT_NAMES);
    }
    for (const overrides of [{ days: 3 }, { days: 3, createdAt: '2026-12-01' }, { staff: { paid: 3000 }, out: { total: 6000 } }, { partners: 30 }]) {
      assert.doesNotThrow(() => checkedTemplates(buildFirmStory(plainFirm(overrides), SEASON)), JSON.stringify(overrides));
    }
  });

  test('speak of "your firm", never of a player', () => {
    for (const f of firms) {
      const text = Object.values(checkedTemplates(buildFirmStory(f, SEASON))).join(' ');
      assert.doesNotMatch(text, /\bplayer\b|\byour account\b/i);
    }
  });
});

describe('checks on a line from the model', () => {
  test('a good line passes and is filled in', () => {
    const result = check(shopStory, 'Your firm\'s shops rang up {shop_sales} this season.');
    assert.deepEqual(result.errors, []);
    assert.equal(result.rendered, 'Your firm\'s shops rang up $4,000 this season.');
  });

  test('a firm with no shop is never given one', () => {
    assert.match(check(bareStory, 'The tills never stopped.').errors.join(), /mentions a shop/);
    assert.deepEqual(check(shopStory, 'The tills never stopped.').errors, []);
  });

  test('profit and loss cannot be known', () => {
    assert.match(check(shopStory, 'A tidy profit for your firm.').errors.join(), /profit or loss/);
    assert.match(check(shopStory, 'No losses to report here.').errors.join(), /profit or loss/);
  });

  test('the money is the firm\'s, not the reader\'s', () => {
    assert.match(check(shopStory, 'You made {shop_sales} this season.').errors.join(), /credits the reader/);
    assert.match(check(shopStory, 'Your earnings were something else.').errors.join(), /credits the reader/);
  });

  test('the firm is never "we"', () => {
    assert.match(check(shopStory, 'We think your firm did well.').errors.join(), /speaks as the firm/);
  });

  test('the total that came in is never called sales, revenue or earnings', () => {
    assert.match(check(shopStory, 'Your firm took {money_in} in revenue.').errors.join(), /calls deposits/);
    assert.match(check(shopStory, 'Sales hit {money_in} this season.').errors.join(), /calls deposits/);
    assert.deepEqual(check(shopStory, '{money_in} moved through your firm\'s accounts.').errors, []);
  });

  test('a clearing house is never congratulated on its earnings', () => {
    assert.match(check(bank, 'Your firm made {transactions} moves, and the income was lovely.').errors.join(), /boasts/);
    assert.deepEqual(check(bank, 'Your firm kept {transactions} transactions moving.').errors, []);
  });

  test('the checks the players have still apply', () => {
    assert.match(check(shopStory, 'Your firm had 5 good days.').errors.join(), /digit/);
    assert.match(check(shopStory, 'Your firm sold more than {shop_sale_count} and then {shop_sales}.').errors.join(), /compares two figures/);
    assert.match(check(shopStory, 'A good year for your firm.').errors.join(), /year/);
    assert.match(check(shopStory, 'Your firm is a {made_up}.').errors.join(), /unknown placeholder/);
  });

  test('a line is not copied from an example of either prompt', () => {
    for (const [slot, text] of FIRM_EXAMPLES.filter(([, t]) => !t.includes('{'))) {
      assert.match(check(shopStory, text, slot).errors.join(), /copies an example/, text);
    }
    assert.match(check(shopStory, 'Clock in. Move money. Repeat.', 'tagline').errors.join(), /copies an example/);
  });

  test('a rejected line is described to the model in fixed words about firms', () => {
    const lines = { highlight: { ok: false, errors: check(shopStory, 'A tidy profit for your firm.').errors } };
    assert.match(feedbackFor(lines), /profit or loss, which cannot be known/);
    const reader = { highlight: { ok: false, errors: check(shopStory, 'You made {shop_sales}.').errors } };
    assert.match(feedbackFor(reader), /it is the firm's money/);
  });
});

describe('writing the lines', () => {
  const facts = firmFactsOf(firms, ACME);

  test('the stand-in model\'s lines are accepted and stored against the firm\'s own hash', async () => {
    const { story } = renderFirm(facts, null);
    const result = await writeLines(story, namesIn(facts), { model: 'stand-in', effort: 'low', ask: mockAsk(story, 2) });
    assert.equal(result.captions.brief, briefHash(story.brief, true));
    assert.deepEqual(SLOT_NAMES.map((slot) => result.captions.lines[slot].source), ['model', 'model', 'model']);
  });

  test('lines from a model put the AI note on the last screen, and say it is the firm\'s totals', async () => {
    const { story } = renderFirm(facts, null);
    const result = await writeLines(story, namesIn(facts), { model: 'stand-in', effort: 'low', ask: mockAsk(story, 2) });
    const shown = renderFirm(facts, result.captions);
    assert.equal(shown.fromModel, 3);
    assert.equal(shown.recap.screens.at(-1).lines.at(-1)[0].t, 'Closing lines written by AI from your firm\'s totals.');
  });

  test('a firm whose name is an ordinary word in its brief is never sent', async () => {
    const odd = plainFirm({ name: 'Monday', weekday: 'Monday', days: 20, in: { total: 5000, players: 100 } });
    const story = buildFirmStory(odd, SEASON);
    assert.ok('favourite_weekday' in story.ph);
    await assert.rejects(writeLines(story, namesIn(odd), { model: 'm', effort: 'low', ask: async () => { throw new Error('should not be asked'); } }), /privacy gate/);
  });

  test('a firm\'s top customer or supplier, when its name reads as a word, is never sent either', async () => {
    const odd = plainFirm({ payer: { name: 'Persona', kind: 'PERSONAL' } });
    const story = buildFirmStory(odd, SEASON);
    assert.deepEqual(namesIn(odd), ['Quill & Co', 'Persona']);
    await assert.rejects(writeLines({ ...story, brief: { ...story.brief, persona: 'Persona' } }, namesIn(odd), { model: 'm', effort: 'low', ask: async () => { throw new Error('no'); } }), /privacy gate/);
  });

  test('lines stored for another firm story, or for a player\'s prompt, are not shown', async () => {
    const { story } = renderFirm(facts, null);
    const result = await writeLines(story, namesIn(facts), { model: 'stand-in', effort: 'low', ask: mockAsk(story, 2) });
    const staleBrief = { ...result.captions, brief: briefHash(story.brief, false) };
    assert.equal(linesToShow(story, staleBrief, namesIn(facts)).fresh, false);
    assert.equal(linesToShow(story, result.captions, namesIn(facts)).fresh, true);
  });

  test('a stored line that no longer passes the checks falls back to the fixed one', async () => {
    const { story } = renderFirm(facts, null);
    const result = await writeLines(story, namesIn(facts), { model: 'stand-in', effort: 'low', ask: mockAsk(story, 2) });
    const bad = structuredClone(result.captions);
    bad.lines.highlight.text = 'A tidy profit for your firm.';
    const shown = linesToShow(story, bad, namesIn(facts));
    assert.equal(shown.fromModel, 2);
    assert.doesNotMatch(shown.shown.highlight, /profit/);
  });
});
