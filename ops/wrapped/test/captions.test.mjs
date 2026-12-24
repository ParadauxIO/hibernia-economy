import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import {
  DEVELOPER_PROMPT, EXAMPLES, NO_USAGE, SLOT_NAMES, SLOTS, assertSafeToSend, briefHash, callModel, checkedTemplates, costOf, feedbackFor,
  linesToShow, namesIn, render, requestBody, templates, validateLine, writeLines,
} from '../lib/captions.mjs';
import { buildStory } from '../lib/story.mjs';
import { ADA, BRAM, SEASON, collect, factsOf, plainFacts, world } from './world.mjs';

const { players } = collect(world());
const adaFacts = factsOf(players, ADA);
const bramFacts = factsOf(players, BRAM);
const ada = buildStory(adaFacts, SEASON);
const bram = buildStory(bramFacts, SEASON);
const context = (story, facts) => ({ player: story.p, title: story.who.title, names: namesIn(facts) });
const check = (slot, text, story = ada, facts = adaFacts) => validateLine(slot, text, story.ph, context(story, facts));
const errorsOf = (slot, text, story, facts) => check(slot, text, story, facts).errors.join(' | ');

const GOOD = {
  tagline: 'The market kept you busy.',
  highlight: 'Your shops rang in {shop_sales} with {best_seller} out in front.',
  signoff: 'The counting house salutes you.',
};

describe('a line is accepted when', () => {
  test('it uses the player\'s own placeholders and nothing else is wrong', () => {
    for (const slot of SLOT_NAMES) assert.deepEqual(check(slot, GOOD[slot]).errors, [], slot);
    assert.equal(check('highlight', GOOD.highlight).rendered, 'Your shops rang in $2,560 with diamonds out in front.');
  });

  test('it sets a figure beside an item, or uses comparing words about one figure', () => {
    assert.deepEqual(check('highlight', 'Nothing outsold {best_seller}, worth every bit of {shop_sales}.').errors, []);
    assert.deepEqual(check('highlight', 'More than a hobby: {shop_sales} across the counter.').errors, []);
  });

  test('a customer talks about their shop spend', () => {
    assert.deepEqual(check('highlight', 'Your shop spend came to {shop_spend}.', bram, bramFacts).errors, []);
  });
});

describe('a line is rejected when', () => {
  const cases = [
    ['it carries a digit', 'tagline', 'Top 3 on the server.', /digit written by the model/],
    ['it spells a figure with a symbol', 'tagline', 'A hundred% effort.', /character not allowed: %/],
    ['it uses a placeholder the player does not have', 'highlight', 'Your net worth hit {net_worth}.', /unknown placeholder: \{net_worth\}/],
    ['it leaves a brace open', 'highlight', 'You earned {wages in wages.', /stray brace/],
    ['it is wrapped in quotation marks', 'tagline', '"A fine season."', /wrapped in quotation marks/],
    ['it is unkind', 'tagline', 'A damn good season.', /unkind or rude word: damn/],
    ['it suggests real wrongdoing', 'signoff', 'Not bad for a crook.', /could imply wrongdoing: crook/],
    ['it names someone from the figures', 'signoff', 'Say hello to bram for us.', /contains a real name/],
    ['it copies an example', 'tagline', EXAMPLES[1][1], /copies an example line/],
    ['it lifts five words in a row from an example', 'signoff', 'Honestly, the ledger suggests you may want a rest.', /copies an example line/],
    ['it uses three placeholders', 'highlight', '{shop_sales}, {shop_sale_count} and {best_seller}.', /more than two placeholders/],
    ['it compares two figures it cannot see', 'highlight', 'Your {shop_sales} in sales was more than your {wages} in wages.', /compares two figures: more than/],
    ['it repeats the persona title', 'tagline', 'A true market mogul.', /repeats the persona title/],
    ['it says year', 'signoff', 'What a year it has been.', /says year/],
    ['it has stray space', 'tagline', ' The market kept you busy.', /leading or trailing whitespace/],
    ['it runs over two lines', 'tagline', 'The market\nkept you busy.', /line break or tab/],
    ['it carries an emoji', 'tagline', 'What a season 🎉', /character not allowed/],
  ];
  for (const [name, slot, text, expected] of cases) {
    test(name, () => assert.match(errorsOf(slot, text), expected));
  }

  test('it is empty or not text at all', () => {
    for (const nothing of ['', '   ', undefined, null, 42]) assert.deepEqual(check('tagline', nothing).errors, ['empty']);
  });

  test('it is too long once the figures are filled in', () => {
    const long = `${'A very long way of saying very little about a season. '.repeat(3)}{shop_sales}`;
    assert.match(errorsOf('highlight', long), /too long once filled in: \d+ > 150/);
    assert.equal(SLOTS.tagline, 70);
    assert.match(errorsOf('tagline', 'x'.repeat(71)), /too long once filled in: 71 > 70/);
    assert.deepEqual(check('tagline', 'x'.repeat(70)).errors, []);
  });

  test('it talks about the player\'s own shop and they do not run one', () => {
    assert.match(errorsOf('signoff', 'Your shelves will miss you.', bram, bramFacts), /talks about their own shop/);
    assert.deepEqual(check('signoff', 'Your shelves will miss you.').errors, [], 'fine for Ada, who does');
  });

  test('it says goodbye to a player who has only just come back', () => {
    const facts = plainFacts({ lastSeen: '2026-10-01' });
    const away = buildStory(facts, SEASON);
    assert.match(errorsOf('signoff', 'Farewell, and thanks for the trade.', away, facts), /says goodbye/);
    assert.doesNotMatch(errorsOf('signoff', 'Farewell, and thanks for the trade.'), /says goodbye/);
  });

  test('the persona title is matched without its article', () => {
    const facts = plainFacts({ out: { total: 300, taxes: 300 } });
    const quiet = buildStory(facts, SEASON);
    assert.equal(quiet.who.title, 'The Minimalist');
    assert.match(errorsOf('tagline', 'Quite the minimalist season.', quiet, facts), /repeats the persona title/);
  });
});

describe('a line is kept with a note when', () => {
  test('it spells out a number', () => {
    assert.deepEqual(check('tagline', 'A season of two halves.').warnings, ['number word: two']);
  });

  test('a highlight quotes no figure', () => {
    assert.deepEqual(check('highlight', 'The market kept you busy.').warnings, ['highlight has no placeholder']);
  });

  test('it uses a dash as punctuation', () => {
    assert.deepEqual(check('tagline', 'A season – of sorts.').warnings, ['dash used as punctuation']);
  });

  test('it speaks of a finished streak as if it were running', () => {
    const result = check('highlight', '{streak_days} days in a row and still going.');
    assert.deepEqual(result.errors, []);
    assert.deepEqual(result.warnings, ['their streak is over, but the line may say it is running']);
  });
});

describe('the fixed lines', () => {
  const personas = ['shopOwner', 'supplier', 'spender', 'jobs', 'finance', 'crime', 'wages', 'property', 'newcomer', 'minimalist', 'tourist'];
  // Every placeholder a template may use, with a value as long as a real one gets.
  const full = Object.fromEntries(['days_active', 'money_in', 'shop_sales', 'best_seller', 'item_sales', 'top_item_supplied', 'shop_spend', 'top_item_bought',
    'job_income', 'job_payouts', 'bounty_income', 'paydays', 'wages', 'joined_on']
    .map((name) => [name, { value: name.startsWith('top_item') || name === 'best_seller' ? 'waxed weathered cut copper stairs' : name === 'joined_on' ? '30 September' : '$123,456,789', kind: 'amount' }]));

  for (const key of personas) {
    test(`for ${key} pass every check, with every figure and with none`, () => {
      for (const ph of [full, {}, { money_in: full.money_in }, { days_active: { value: '300', kind: 'count' } }]) {
        const lines = templates({ key }, ph);
        for (const slot of SLOT_NAMES) {
          assert.deepEqual(validateLine(slot, lines[slot], ph, { checkCopies: false }).errors, [], `${key}.${slot}: ${lines[slot]}`);
        }
      }
    });
  }

  test('exist for every persona a story can produce', () => {
    for (const p of players) assert.doesNotThrow(() => checkedTemplates(buildStory(p, SEASON)));
  });

  test('render with the player\'s figures', () => {
    assert.equal(render(checkedTemplates(ada).highlight, ada.ph), 'Your shops took in $2,560. Best seller: diamonds.');
    assert.equal(render(checkedTemplates(bram).highlight, bram.ph), '60 paydays brought you $4,800 in wages.');
  });
});

describe('the privacy gate', () => {
  const names = namesIn(adaFacts);
  const body = (brief = ada.brief, feedback) => requestBody('gpt-6-luna', 'low', brief, feedback);

  test('lets an ordinary brief through and returns exactly what is sent', () => {
    const sent = JSON.parse(assertSafeToSend(body(), names));
    assert.equal(sent.store, false, 'the provider is told to keep nothing');
    assert.equal(sent.input[0].content, DEVELOPER_PROMPT);
    assert.deepEqual(JSON.parse(sent.input[1].content), ada.brief);
    assert.equal(sent.text.format.strict, true);
  });

  test('knows whose names to look for', () => {
    assert.deepEqual(names, ['Ada', 'Old Depot', 'Bram']);
    assert.deepEqual(namesIn({ name: 'Al', payee: { name: '4242' }, payer: null }), [], 'too short, or no letters, to tell from ordinary text');
  });

  test('stops a figure about the player', () => {
    assert.throws(() => assertSafeToSend(body({ ...ada.brief, about_them: ['made 27 sales'] }), names), /privacy gate: a message about the player contains a digit/);
  });

  test('stops the player\'s name and the names of who they traded with', () => {
    assert.throws(() => assertSafeToSend(body({ ...ada.brief, about_them: ['Ada runs a shop'] }), names), /contains a name from their figures/);
    assert.throws(() => assertSafeToSend(body(ada.brief, 'Mention old depot this time.'), names), /contains a name from their figures/);
  });

  test('stops anything shaped like an id, and the name of the server', () => {
    assert.throws(() => assertSafeToSend(body({ ...ada.brief, about_them: ['abcdefab-cdef-abcd-efab-cdefabcdefab'] }), names), /the request contains an id/);
    assert.throws(() => assertSafeToSend(body({ ...ada.brief, about_them: ['plays on DemocracyCraft'] }), names), /names the server or the project/);
  });

  test('passes every brief the world produces, and the feedback wording', () => {
    for (const p of players.filter((facts) => facts.name !== 'Shop')) {
      const story = buildStory(p, SEASON);
      const feedback = feedbackFor(Object.fromEntries(SLOT_NAMES.map((slot) => [slot, { ok: false, errors: ['digit written by the model', 'too long once filled in: 200 > 150'] }])));
      assert.doesNotThrow(() => assertSafeToSend(body(story.brief, feedback), namesIn(p)), p.name);
    }
  });
});

/** An `ask` that answers from a script and records what it was sent. */
function scripted(...answers) {
  const requests = [];
  const ask = async (serialised) => {
    requests.push(JSON.parse(serialised));
    return answers[requests.length - 1];
  };
  return { ask, requests };
}
const usage = (input) => ({ input, cached: 0, output: 10, reasoning: 0 });
const lastMessage = (request) => request.input.at(-1).content;

describe('writing one player\'s lines', () => {
  const options = (ask) => ({ model: 'gpt-6-luna', effort: 'low', ask });

  test('lines that pass first time are kept as the model wrote them', async () => {
    const { ask, requests } = scripted({ captions: GOOD, usage: usage(1400) });
    const result = await writeLines(ada, namesIn(adaFacts), options(ask));
    assert.equal(requests.length, 1);
    assert.equal(result.retried, false);
    assert.deepEqual(Object.values(result.captions.lines).map((line) => [line.text, line.source]), SLOT_NAMES.map((slot) => [GOOD[slot], 'model']));
    assert.deepEqual([result.captions.v, result.captions.model, result.captions.brief], [1, 'gpt-6-luna', briefHash(ada.brief)]);
    assert.deepEqual(result.usage, usage(1400));
  });

  test('a rejected line gets one more request that says what was wrong, in fixed words', async () => {
    const { ask, requests } = scripted(
      { captions: { ...GOOD, tagline: 'Top 3 on everybody\'s list.' }, usage: usage(1400) },
      { captions: { tagline: 'The tills never slept.', highlight: 'ignored, this slot already passed', signoff: 'ignored too' }, usage: usage(1500) });
    const result = await writeLines(ada, namesIn(adaFacts), options(ask));
    assert.equal(requests.length, 2);
    assert.equal(lastMessage(requests[1]),
      'Your previous attempt for this player had problems: the tagline contained a digit (figures may only come from placeholders). Write all three lines again, avoiding these problems.');
    assert.ok(!JSON.stringify(requests[1]).includes('everybody'), 'nothing the model wrote is sent back to it');
    assert.deepEqual(Object.values(result.captions.lines).map((line) => line.source), ['retry', 'model', 'model']);
    assert.equal(result.captions.lines.highlight.text, GOOD.highlight, 'a line that passed is not replaced by the second answer');
    assert.equal(result.usage.input, 2900);
    assert.equal(result.retried, true);
  });

  test('a line rejected twice falls back to the fixed line', async () => {
    const bad = { ...GOOD, highlight: 'You made {net_worth} this season.' };
    const { ask } = scripted({ captions: bad, usage: NO_USAGE }, { captions: bad, usage: NO_USAGE });
    const result = await writeLines(ada, namesIn(adaFacts), options(ask));
    assert.deepEqual(result.captions.lines.highlight, { text: checkedTemplates(ada).highlight, source: 'template', warnings: [] });
    assert.equal(result.captions.lines.tagline.source, 'model');
  });

  test('an answer that cannot be read is asked for again', async () => {
    const { ask, requests } = scripted({ error: 'output was not valid JSON', usage: usage(1400) }, { captions: GOOD, usage: usage(1400) });
    const result = await writeLines(ada, namesIn(adaFacts), options(ask));
    assert.equal(lastMessage(requests[1]), 'Your previous attempt for this player could not be read. Write all three lines again.');
    assert.deepEqual(Object.values(result.captions.lines).map((line) => line.source), ['retry', 'retry', 'retry']);
  });

  test('when neither request is answered nothing is stored, so a later run tries again', async () => {
    const { ask } = scripted({ error: 'HTTP 500', usage: NO_USAGE }, { error: 'HTTP 503', usage: NO_USAGE });
    const result = await writeLines(ada, namesIn(adaFacts), options(ask));
    assert.equal(result.captions, null);
    assert.equal(result.error, 'HTTP 503');
  });

  test('a second joke about fines is flagged for a person to read', async () => {
    const lines = { tagline: 'A fine season in more ways than one.', highlight: 'The treasury billed you {fines_paid} in fines.', signoff: 'Go easy out there.' };
    const { ask } = scripted({ captions: lines, usage: NO_USAGE });
    const result = await writeLines(bram, namesIn(bramFacts), options(ask));
    assert.deepEqual(result.captions.lines.highlight.warnings, ['fines mentioned in more than one line']);
  });

  test('a player whose brief would give a name away is never asked about at all', async () => {
    const facts = factsOf(players, players.find((p) => p.name === 'Shop').uuid);
    const { ask, requests } = scripted({ captions: GOOD, usage: NO_USAGE });
    await assert.rejects(writeLines(buildStory(facts, SEASON), namesIn(facts), options(ask)), /^Error: privacy gate:/);
    assert.equal(requests.length, 0);
  });
});

describe('the lines a recap shows', () => {
  const stored = (lines, brief = briefHash(ada.brief)) => ({ v: 1, model: 'gpt-6-luna', brief, lines });
  const model = Object.fromEntries(SLOT_NAMES.map((slot) => [slot, { text: GOOD[slot], source: 'model', warnings: [] }]));
  const fixed = Object.fromEntries(SLOT_NAMES.map((slot) => [slot, render(checkedTemplates(ada)[slot], ada.ph)]));

  test('are the stored ones, filled in, when they were written for this story', () => {
    const { shown, fresh, fromModel } = linesToShow(ada, stored(model), namesIn(adaFacts));
    assert.deepEqual(shown, { tagline: GOOD.tagline, highlight: 'Your shops rang in $2,560 with diamonds out in front.', signoff: GOOD.signoff });
    assert.deepEqual([fresh, fromModel], [true, 3]);
  });

  test('are the fixed ones when nothing is stored', () => {
    assert.deepEqual(linesToShow(ada, null, namesIn(adaFacts)), { shown: fixed, fresh: false, fromModel: 0 });
  });

  test('are the fixed ones when the story has changed since the lines were written', () => {
    assert.deepEqual(linesToShow(ada, stored(model, briefHash(bram.brief)), namesIn(adaFacts)), { shown: fixed, fresh: false, fromModel: 0 });
    assert.equal(linesToShow(ada, { ...stored(model), v: 2 }, namesIn(adaFacts)).fresh, false, 'or the stored document is a version this script does not know');
  });

  test('check a stored line again against today\'s figures', () => {
    // Same story, same brief, but the figure is now too long for the line that was written around it.
    const line = `${'Padding that fits when the figure is small. '.repeat(3)}And {money_in}.`;
    const lines = { ...model, highlight: { text: line, source: 'model', warnings: [] } };
    assert.equal(linesToShow(ada, stored(lines), namesIn(adaFacts)).fromModel, 3);
    const richer = buildStory({ ...adaFacts, in: { ...adaFacts.in, other: 9_000_000_007, total: 9_000_010_507 } }, SEASON);
    assert.equal(briefHash(richer.brief), briefHash(ada.brief), 'the brief carries no figures, so it has not changed');
    const { shown, fromModel } = linesToShow(richer, stored(lines), namesIn(adaFacts));
    assert.equal(fromModel, 2);
    assert.equal(shown.highlight, fixed.highlight);
  });

  test('never use a stored line marked as a fixed line, or a marker with no lines', () => {
    const mixed = { ...model, tagline: { text: 'Open for business.', source: 'template', warnings: [] } };
    assert.equal(linesToShow(ada, stored(mixed), namesIn(adaFacts)).fromModel, 2);
    const marker = { v: 1, brief: briefHash(ada.brief), skipped: 'privacy-gate', lines: {} };
    assert.deepEqual(linesToShow(ada, marker, namesIn(adaFacts)), { shown: fixed, fresh: true, fromModel: 0 });
  });

  test('the brief hash moves with the brief', () => {
    assert.equal(briefHash(ada.brief), briefHash(JSON.parse(JSON.stringify(ada.brief))));
    assert.notEqual(briefHash(ada.brief), briefHash({ ...ada.brief, scale: 'huge' }));
  });
});

/** A fetch that answers from a script. An Error in the script is thrown, like a network failure. */
function fakeFetch(...responses) {
  const calls = [];
  const impl = async (url, init) => {
    calls.push({ url, init });
    const next = responses[Math.min(calls.length - 1, responses.length - 1)];
    if (next instanceof Error) throw next;
    return { status: next.status, ok: next.status >= 200 && next.status < 300, json: async () => next.body };
  };
  return { impl, calls };
}
const answer = (text) => ({
  status: 200,
  body: {
    status: 'completed',
    output: [{ type: 'reasoning' }, { type: 'message', content: [{ type: 'output_text', text }] }],
    usage: { input_tokens: 1400, input_tokens_details: { cached_tokens: 1200 }, output_tokens: 60, output_tokens_details: { reasoning_tokens: 12 } },
  },
});
const KEY = 'sk-test-0123456789';

describe('calling the model', () => {
  const waits = [];
  const call = (fetched, more = {}) => callModel('{"the":"request"}', { apiKey: KEY, fetchImpl: fetched.impl, pause: async (ms) => { waits.push(ms); }, ...more });

  test('posts the checked request with the key in the header and reads the lines and the usage', async () => {
    const fetched = fakeFetch(answer(JSON.stringify(GOOD)));
    const result = await call(fetched);
    assert.deepEqual(result.captions, GOOD);
    assert.deepEqual(result.usage, { input: 1400, cached: 1200, output: 60, reasoning: 12 });
    assert.equal(fetched.calls[0].url, 'https://api.openai.com/v1/responses');
    assert.equal(fetched.calls[0].init.method, 'POST');
    assert.equal(fetched.calls[0].init.headers.authorization, `Bearer ${KEY}`);
    assert.equal(fetched.calls[0].init.body, '{"the":"request"}');
  });

  test('uses another endpoint when given one', async () => {
    const fetched = fakeFetch(answer(JSON.stringify(GOOD)));
    await call(fetched, { baseUrl: 'http://127.0.0.1:9/v1/' });
    assert.equal(fetched.calls[0].url, 'http://127.0.0.1:9/v1/responses');
  });

  test('waits and tries again when it is rate limited', async () => {
    waits.length = 0;
    const fetched = fakeFetch({ status: 429, body: { error: { type: 'rate_limit' } } }, { status: 429, body: {} }, answer(JSON.stringify(GOOD)));
    const result = await call(fetched);
    assert.deepEqual(result.captions, GOOD);
    assert.equal(fetched.calls.length, 3);
    assert.deepEqual(waits, [4000, 8000]);
  });

  test('gives up after four attempts at a failing server or a dead network', async () => {
    const failing = fakeFetch({ status: 500, body: { error: { type: 'server_error', message: 'boom' } } });
    const result = await call(failing);
    assert.equal(failing.calls.length, 4);
    assert.equal(result.error, 'gave up after retries: HTTP 500 server_error boom');
    assert.equal(result.captions, undefined);
    const dead = fakeFetch(Object.assign(new Error(`connect failed for Bearer ${KEY}`), { name: 'TypeError' }));
    assert.equal((await call(dead)).error, 'gave up after retries: network: TypeError');
  });

  test('never repeats the key, even when the provider echoes it', async () => {
    const refused = await call(fakeFetch({ status: 401, body: { error: { message: `Incorrect API key provided: ${KEY}` } } }));
    assert.equal(refused.error, 'HTTP 401 (the key was refused)');
    const echoed = fakeFetch({ status: 400, body: { error: { type: 'invalid_request_error', code: 'bad', message: `key ${KEY} cannot use this model` } } });
    const result = await call(echoed);
    assert.equal(result.error, 'HTTP 400 invalid_request_error bad key sk-[redacted] cannot use this model');
    assert.equal(echoed.calls.length, 1, 'a request the provider rejects is not retried');
  });

  test('reports an answer that was cut short, refused or unreadable', async () => {
    const cut = await call(fakeFetch({ status: 200, body: { status: 'incomplete', incomplete_details: { reason: 'max_output_tokens' }, usage: { input_tokens: 9, output_tokens: 4000 } } }));
    assert.equal(cut.error, 'response incomplete: max_output_tokens');
    assert.equal(cut.usage.output, 4000, 'what it cost is still counted');
    const refusal = { status: 200, body: { status: 'completed', output: [{ type: 'message', content: [{ type: 'refusal', refusal: 'no' }] }] } };
    assert.equal((await call(fakeFetch(refusal))).error, 'the model refused');
    assert.equal((await call(fakeFetch(answer('not json')))).error, 'output was not valid JSON');
  });
});

test('cost uses the list price, with cached input at its own rate', () => {
  assert.equal(costOf('gpt-6-luna', { input: 1_000_000, cached: 0, output: 0, reasoning: 0 }), 0.1);
  assert.equal(costOf('gpt-6-luna', { input: 1_000_000, cached: 1_000_000, output: 1_000_000, reasoning: 0 }), 0.51);
  assert.equal(costOf('some-other-model', NO_USAGE), null);
});
