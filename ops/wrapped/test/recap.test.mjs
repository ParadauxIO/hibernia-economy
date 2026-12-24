import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { renderPlayer } from '../lib/build.mjs';
import { briefHash } from '../lib/captions.mjs';
import { LIMITS, buildRecap, recapProblem, recapToText } from '../lib/recap.mjs';
import { buildStory } from '../lib/story.mjs';
import { ADA, BRAM, CLEO, EDGE, SEASON, collect, factsOf, plainFacts, world } from './world.mjs';

const { players } = collect(world());
const recapOf = (id) => renderPlayer(factsOf(players, id), null).recap;
const screen = (recap, title) => recap.screens.find((s) => s.title === title);
const textOf = (lines) => lines.map((line) => line.map((segment) => segment.t).join(''));
const SHOWN = { tagline: 'A tagline.', highlight: 'A highlight.', signoff: 'A signoff.' };

describe('a full recap', () => {
  const ada = recapOf(ADA);
  const bram = recapOf(BRAM);

  test('has a screen for each part of the season that has something in it', () => {
    assert.deepEqual(ada.screens.map((s) => s.title), ['Your 2026 Wrapped', 'Money in', 'Money out', 'Shops', 'People', 'Market Mogul']);
  });

  test('opens with the player\'s name, their activity and the dates it covers', () => {
    assert.deepEqual(textOf(screen(ada, 'Your 2026 Wrapped').lines), [
      'Here is your season on the ledger, Ada.',
      'Money moved on your account on 45 days, in 128 transactions.',
      'Your longest run was 40 days in a row, ending on 9 November.',
      'You were busiest on Thursdays.',
      'Covers 1 March to 20 December, your personal account only.',
    ]);
  });

  test('lists income largest first, with what is left over as one row, and never the opening balance', () => {
    assert.deepEqual(textOf(screen(ada, 'Money in').lines), ['$10,507 came into your account.', 'Chest shops: $10,000', 'Wages: $500 (5 paydays)', 'Everything else: $7']);
    assert.ok(!recapToText(ada).includes('12,000'));
  });

  test('shows tax after refunds and fines as the government recorded them', () => {
    assert.deepEqual(textOf(screen(bram, 'Money out').lines), [
      '$24,940 went out.', 'Payments sent: $12,000', 'Chest shops: $11,740', 'Fines: $600 (2 fines)', 'Taxes: $575', 'Everything else: $25',
    ]);
  });

  test('tells a shop owner about their shop and a customer about their shopping', () => {
    assert.deepEqual(textOf(screen(ada, 'Shops').lines), [
      'Your own shops made 27 sales, taking in $2,560.', 'Best seller: diamonds.',
      'You sold to other players\' shops 6 times, making $600.', 'Top earner: iron ingots.',
    ]);
    assert.deepEqual(textOf(screen(bram, 'Shops').lines), ['You bought from shops 28 times, spending $11,740.']);
  });

  test('names who they traded with exactly as written, markup and all', () => {
    const people = screen(bram, 'People');
    assert.deepEqual(textOf(people.lines), ['You exchanged money with 3 different players and firms.', 'You paid the most to <red>Acme.', '<red>Acme paid you the most.']);
    assert.ok(people.lines[1].some((segment) => segment.t === '<red>Acme' && segment.s === 'hl'), 'the name is a segment of its own, never joined to markup');
  });

  test('closes with the persona, the three lines and their best rankings', () => {
    assert.deepEqual(textOf(screen(bram, 'Model Employee').lines), [
      'Your 2026 persona',
      'Clocked in and paid on time.',
      '60 paydays brought you $4,800 in wages.',
      '#1 on the server for active days',
      '#1 on the server for wages',
      '#1 on the server for tax paid',
      'See you at work.',
      'Out of 5 players seen in the last 90 days.',
    ]);
  });
});

describe('a short recap', () => {
  test('is two screens with the little there is to say', () => {
    const cleo = recapOf(CLEO);
    assert.deepEqual(cleo.screens.map((s) => s.title), ['Your 2026 Wrapped', 'New Arrival']);
    assert.deepEqual(textOf(cleo.screens[0].lines), [
      'Here is your season on the ledger, Cleo.',
      'You joined on 10 December.',
      'Money moved on your account on 2 days, in 3 transactions.',
      '$500 came in and $60 went out.',
      'You bought from shops 2 times, spending $60.',
      'Biggest buy: bread.',
      'Covers 1 March to 20 December, your personal account only.',
    ]);
    assert.deepEqual(textOf(cleo.screens[1].lines), ['Your 2026 persona', 'New in town.', 'You arrived on 10 December. Welcome.', 'Your first full season starts here.']);
  });

  test('never says "1 days"', () => {
    assert.ok(textOf(recapOf(EDGE).screens[0].lines).includes('Money moved on your account on a single day.'));
  });
});

describe('the closing screen', () => {
  const story = buildStory(factsOf(players, ADA), SEASON);
  const closing = (options) => textOf(buildRecap(story, SHOWN, SEASON, options).screens.at(-1).lines);

  test('says so when a model wrote any of the lines, and only then', () => {
    assert.ok(closing({ aiNote: true, fromModel: 1 }).includes('Closing lines written by AI from your totals.'));
    assert.ok(!closing({ aiNote: true, fromModel: 0 }).some((line) => line.includes('AI')));
    assert.ok(!closing({ aiNote: false, fromModel: 3 }).some((line) => line.includes('AI')));
  });

  test('renders stored lines through the same path the build uses', () => {
    const lines = Object.fromEntries(Object.entries({ tagline: 'The market kept you busy.', highlight: 'Your shops rang in {shop_sales}.', signoff: 'The counting house salutes you.' })
      .map(([slot, text]) => [slot, { text, source: 'model', warnings: [] }]));
    const rendered = renderPlayer(factsOf(players, ADA), { v: 1, brief: briefHash(story.brief), lines });
    assert.equal(rendered.fromModel, 3);
    assert.ok(textOf(rendered.recap.screens.at(-1).lines).includes('Your shops rang in $2,560.'));
  });
});

describe('the contract with Treasury', () => {
  test('every recap the world produces is inside it', () => {
    for (const p of players) assert.equal(recapProblem(renderPlayer(p, null).recap), null, p.name);
  });

  test('a player with something in every section still fits', () => {
    const everything = plainFacts({
      days: 300, txns: 9000, paydays: 250, jobTxns: 900, streak: 120, streakEnd: '2026-12-20', busiestTxns: 400, bestDay: '2026-07-01', bestDayIncome: 90000,
      in: { total: 900000, wages: 100000, shop: 200000, property: 90000, business: 80000, crime: 70000, jobs: 60000, transfers: 50000, api: 40000, other: 210000 },
      out: { total: 800000, shop: 100000, property: 90000, business: 80000, crime: 70000, jobs: 60000, transfers: 50000, api: 40000, taxes: 30000, fines: 20000, other: 260000 },
      taxes: 30000, fines: { count: 12, total: 20000 },
      shop: { ownSales: 200000, ownTrades: 5000, restock: 1000, supplied: 30000, suppliedTrades: 300, spend: 100000, spendTrades: 900 },
      items: { bestSeller: { material: 'DIAMOND', share: 0.6 }, supplied: { material: 'OAK_LOG', share: 0.3 }, bought: { material: 'BREAD', share: 0.2 } },
      partners: 80, payee: { name: 'N'.repeat(255), kind: 'BUSINESS' }, payer: { name: 'P'.repeat(255), kind: 'PERSONAL' },
      rank: { txns: 1, days: 1, total: 1, wagesAmount: 1, wages: 1, shop: 1, jobs: 1, business: 1, taxes: 1, fines: 1 },
    });
    const { recap } = renderPlayer(everything, null);
    assert.equal(recapProblem(recap), null);
    assert.equal(recap.screens.length, 6);
    assert.ok(Math.max(...recap.screens.map((s) => s.lines.length)) <= LIMITS.lines);
    const payee = screen(recap, 'People').lines[1].find((segment) => segment.s === 'hl').t;
    assert.equal(payee, `${'N'.repeat(59)}…`, 'a name as long as the column allows is cut to sixty characters');
  });

  test('anything outside it is named', () => {
    const line = [{ t: 'x' }];
    const good = { v: 1, screens: [{ title: 'T', lines: [line] }] };
    assert.equal(recapProblem(good), null);
    const cases = [
      [{ ...good, v: 2 }, 'wrong version'],
      [{ v: 1, screens: [] }, 'screen count'],
      [{ v: 1, screens: Array(13).fill(good.screens[0]) }, 'screen count'],
      [{ v: 1, screens: [{ title: ' ', lines: [line] }] }, 'title'],
      [{ v: 1, screens: [{ title: 'T'.repeat(61), lines: [line] }] }, 'title'],
      [{ v: 1, screens: [{ title: 'T', lines: [] }] }, 'line count on "T"'],
      [{ v: 1, screens: [{ title: 'T', lines: Array(15).fill(line) }] }, 'line count on "T"'],
      [{ v: 1, screens: [{ title: 'T', lines: [[]] }] }, 'segment count on "T"'],
      [{ v: 1, screens: [{ title: 'T', lines: [Array(13).fill({ t: 'x' })] }] }, 'segment count on "T"'],
      [{ v: 1, screens: [{ title: 'T', lines: [[{ t: '' }]] }] }, 'segment text on "T"'],
      [{ v: 1, screens: [{ title: 'T', lines: [[{ t: 'x'.repeat(301) }]] }] }, 'segment text on "T"'],
      [{ v: 1, screens: [{ title: 'T', lines: [[{ t: 'x', s: 'blink' }]] }] }, 'style on "T"'],
    ];
    for (const [recap, problem] of cases) assert.equal(recapProblem(recap), problem);
    assert.equal(recapProblem({ v: 1, screens: Array(12).fill({ title: 'T'.repeat(60), lines: Array(14).fill(Array(12).fill({ t: 'x'.repeat(300), s: 'money' })) }) }), null, 'exactly at every limit');
  });

  test('a recap that would break it is never built', () => {
    const story = buildStory(factsOf(players, ADA), SEASON);
    assert.throws(() => buildRecap(story, { ...SHOWN, highlight: 'x'.repeat(301) }, SEASON, {}), /breaks the contract: segment text/);
  });
});
