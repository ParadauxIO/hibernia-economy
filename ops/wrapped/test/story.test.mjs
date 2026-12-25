import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { buildStory, derive, persona, placeholders, rankings, scale, shopSize, tier } from '../lib/story.mjs';
import { ADA, BRAM, CLEO, EDGE, SEASON, SHOP, collect, factsOf, plainFacts, randomSource, world } from './world.mjs';

const { players } = collect(world());
const story = (id) => buildStory(factsOf(players, id), SEASON);
const told = (overrides) => buildStory(plainFacts(overrides), SEASON);

describe('persona', () => {
  test('follows where the money came from', () => {
    assert.equal(story(ADA).who.key, 'shopOwner');
    assert.equal(story(BRAM).who.title, 'Model Employee');
    assert.equal(told({ in: { total: 9000, jobs: 9000 }, jobTxns: 300 }).who.title, 'The Grinder');
    assert.equal(told({ in: { total: 9000, crime: 9000 } }).who.title, 'Bounty Hunter');
    assert.equal(told({ in: { total: 9000, property: 9000 } }).who.title, 'Property Baron');
  });

  test('a shop owner is a mogul only near the top of the server', () => {
    const owner = { in: { total: 9000, shop: 9000 }, shop: { ownSales: 9000, ownTrades: 200 } };
    assert.equal(told(owner).who.title, 'Shopkeeper');
    assert.equal(told({ ...owner, rank: { shop: 2 } }).who.title, 'Market Mogul');
  });

  test('someone who mostly sells to other shops is a supplier, not a shopkeeper', () => {
    assert.equal(told({ in: { total: 9000, shop: 9000 }, shop: { supplied: 9000, suppliedTrades: 80 } }).who.title, 'The Supplier');
  });

  test('spending only names a player who has no clear way of earning', () => {
    const spender = { out: { total: 60000, shop: 60000 }, shop: { spend: 60000, spendTrades: 90 } };
    assert.equal(told(spender).who.title, 'Big Spender');
    assert.equal(told({ ...spender, out: { total: 4000, shop: 4000 }, shop: { spend: 4000, spendTrades: 9 } }).who.title, 'Loyal Customer');
    assert.equal(told({ ...spender, in: { total: 9000, wages: 9000 }, paydays: 90 }).who.title, 'Model Employee');
  });

  test('a persona about money needs real money behind it', () => {
    assert.equal(told({ in: { total: 800, wages: 800 }, paydays: 10 }).who.title, 'The Minimalist', 'a few small paydays');
    assert.equal(told({ in: { total: 1000, wages: 1000 }, paydays: 10 }).who.title, 'Model Employee');
    // Two sales of a banknote do not make a shopkeeper, and ten small paydays do not make an employee.
    assert.equal(story(SHOP).who.title, 'The Minimalist');
    // Money passed between players is mostly deposits going round, so it takes ten times as much.
    assert.equal(told({ in: { total: 9000, transfers: 9000 } }).who.title, 'The Minimalist');
    assert.equal(told({ in: { total: 12000, transfers: 12000 } }).who.title, 'The Financier');
  });

  test('the next persona is tried when the first has too little behind it', () => {
    const facts = { in: { total: 600, wages: 600 }, out: { total: 5000, shop: 5000 }, shop: { spend: 5000, spendTrades: 30 } };
    assert.equal(told(facts).who.title, 'Loyal Customer');
  });

  test('a player active on many days with no money to speak of is not given a trade', () => {
    assert.equal(told({ out: { total: 300, taxes: 300 } }).who.title, 'The Minimalist', 'only ever paid tax');
    assert.equal(told({ firstSeen: '2026-12-01', out: { total: 300, taxes: 300 } }).who.title, 'New Arrival');
  });

  test('a player with a thin history gets a persona about arriving, never one about money', () => {
    assert.equal(story(CLEO).who.title, 'New Arrival');
    assert.equal(story(EDGE).who.title, 'The Minimalist', 'seen for months, with a quiet ledger');
    assert.equal(told({ days: 2, firstSeen: '2026-08-01', lastSeen: '2026-08-09' }).who.title, 'The Tourist', 'seen for nine days, months ago');
  });
});

describe('what follows from the dates', () => {
  test('a streak is live only when it reaches the end of the season', () => {
    const live = (streakEnd) => derive(plainFacts({ streak: 9, streakEnd }), SEASON).streakLive;
    assert.equal(live('2026-12-20'), true);
    assert.equal(live('2026-12-19'), true, 'the last day may not have been played yet when the build ran');
    assert.equal(live('2026-12-18'), false);
  });

  test('a player is away after thirty days unseen, and new for their first thirty', () => {
    assert.equal(derive(plainFacts({ lastSeen: '2026-11-19' }), SEASON).away, true);
    assert.equal(derive(plainFacts({ lastSeen: '2026-11-20' }), SEASON).away, false);
    assert.equal(derive(plainFacts({ firstSeen: '2026-11-20' }), SEASON).newcomer, true);
    assert.equal(derive(plainFacts({ firstSeen: '2026-11-19' }), SEASON).newcomer, false);
  });

  test('the full recap needs the configured number of active days', () => {
    assert.equal(derive(plainFacts({ days: 6 }), SEASON).thin, true);
    assert.equal(derive(plainFacts({ days: 7 }), SEASON).thin, false);
    assert.equal(derive(plainFacts({ days: 7 }), { ...SEASON, fullStoryDays: 10 }).thin, true);
  });
});

describe('scale and standing', () => {
  test('scale goes by standing, and by days alone at the quiet end', () => {
    assert.equal(scale(derive(plainFacts({ days: 1 }), SEASON)), 'tiny');
    assert.equal(scale(derive(plainFacts({ days: 4 }), SEASON)), 'small');
    assert.equal(scale(derive(plainFacts(), SEASON)), 'moderate');
    assert.equal(scale(derive(plainFacts({ rank: { days: 50 } }), SEASON)), 'big');
    assert.equal(scale(derive(plainFacts({ rank: { txns: 10 } }), SEASON)), 'huge');
  });

  test('a rank with nothing behind it is never a standing', () => {
    assert.equal(tier(1, 1000, 0), null, 'everyone with no fines shares first place');
    assert.equal(tier(3, 1000, 5), 'podium');
    assert.equal(tier(10, 1000, 5), 'top-ten');
    assert.equal(tier(11, 5000, 5), 'top-one-percent');
    assert.equal(tier(11, 1000, 5), 'top-five-percent');
    assert.equal(tier(51, 1000, 5), null);
  });

  test('at most four rankings are told, the strongest first', () => {
    const p = derive(plainFacts({
      in: { total: 90000, shop: 30000, jobs: 20000, wages: 10000, business: 10000 }, taxes: 500, fines: { count: 3, total: 900 },
      rank: { total: 9, shop: 1, jobs: 2, wagesAmount: 3, business: 8, taxes: 7, fines: 4, days: 6 },
    }), SEASON);
    const ranked = rankings(p, SEASON);
    assert.deepEqual(ranked.map((r) => r.label), ['chest-shop income', 'job income', 'wages', 'fines paid']);
    assert.deepEqual(ranked.map((r) => r.tier), ['podium', 'podium', 'podium', 'top-ten']);
  });

  test('a shop is called small, medium or large', () => {
    const size = (shop, more = {}) => shopSize(derive(plainFacts({ shop, in: { shop: shop.ownSales }, ...more }), SEASON));
    assert.equal(size({ ownTrades: 10, ownSales: 90000 }), null, 'too few sales to be a shop at all');
    assert.equal(size({ ownTrades: 40, ownSales: 90000 }), 'small');
    assert.equal(size({ ownTrades: 400, ownSales: 3000 }), 'small');
    assert.equal(size({ ownTrades: 400, ownSales: 30000 }), 'medium');
    assert.equal(size({ ownTrades: 400, ownSales: 300000 }), 'large');
    assert.equal(size({ ownTrades: 400, ownSales: 30000 }, { rank: { shop: 4 } }), 'large');
  });
});

describe('the figures a line may quote', () => {
  test('each is the exact value, formatted', () => {
    const { ph } = story(BRAM);
    const values = Object.fromEntries(Object.entries(ph).map(([name, v]) => [name, v.value]));
    assert.deepEqual(values, {
      joined_on: '15 April', days_active: '61', streak_days: '60', transactions: '151', money_in: '$4,825', paydays: '60', wages: '$4,800',
      shop_spend: '$11,740', taxes_paid: '$575', fines_paid: '$600', fines_count: '2', busiest_day: '5 October', busiest_day_transactions: '28',
      favourite_weekday: 'Monday', top_payee: '<red>Acme', top_payer: '<red>Acme', wages_rank: '#1', fines_rank: '#1',
    });
  });

  test('each knows what kind of value it is', () => {
    const { ph } = story(ADA);
    const kinds = Object.fromEntries(Object.entries(ph).map(([name, v]) => [name, v.kind]));
    assert.deepEqual(kinds, {
      days_active: 'count', streak_days: 'count', transactions: 'count', money_in: 'amount', paydays: 'count', wages: 'amount',
      shop_sales: 'amount', shop_sale_count: 'count', item_sales: 'amount', best_seller: 'item', top_item_supplied: 'item',
      favourite_weekday: 'weekday', top_payee: 'name', top_payer: 'name', shop_income_rank: 'rank', wages_rank: 'rank',
    });
  });

  test('a count is only offered from two upwards, so it can never read "1 days"', () => {
    assert.ok(!('days_active' in story(EDGE).ph));
    assert.ok(!('fines_count' in placeholders(derive(plainFacts({ fines: { count: 1, total: 900 } }), SEASON))));
  });

  test('a shop figure is only offered to someone who runs a shop', () => {
    const names = Object.keys(story(SHOP).ph);
    assert.ok(!names.includes('shop_sales') && !names.includes('best_seller') && !names.includes('shop_sale_count'), names.join(' '));
  });

  test('the description of a streak says whether it is still running', () => {
    assert.match(story(ADA).ph.streak_days.desc, /ended earlier in the season/);
    assert.match(placeholders(derive(plainFacts({ streak: 12, streakEnd: '2026-12-20' }), SEASON)).streak_days.desc, /still going today/);
  });
});

describe('the brief a model is given', () => {
  test('says what is true about the player in words', () => {
    const { brief } = story(BRAM);
    assert.equal(brief.persona, 'Model Employee');
    assert.ok(brief.about_them.includes('wages were their biggest source of money'));
    assert.ok(brief.about_them.includes('paid more in fines than in tax'));
    assert.ok(brief.about_them.includes('spent more in chest shops than they made from them'));
    assert.ok(brief.about_them.includes('holds down a job with regular paydays'));
    assert.equal(brief.details.shop_role, 'does not run a shop; a customer of other players\' shops');
    assert.equal(brief.details.top_payee_is, 'a firm');
    assert.deepEqual(Object.keys(brief.placeholders), Object.keys(story(BRAM).ph));
  });

  test('tells the model how much of the total a top item made up', () => {
    assert.equal(story(ADA).brief.details.best_selling_item_in_their_shops, 'diamonds, which made up most of their own shops\' sales');
  });

  test('the tone is fixed per player, and gentle for a quiet season', () => {
    assert.equal(story(ADA).brief.angle, story(ADA).brief.angle);
    const gentle = ['warm and welcoming', 'dry wit', 'understated and deadpan'];
    for (let i = 0; i < 40; i += 1) {
      const { brief } = told({ uuid: String(i).padStart(32, '0'), days: 2 });
      assert.ok(gentle.includes(brief.angle), brief.angle);
    }
  });

  test('never carries a digit, a name or an id, whatever the figures are', () => {
    const random = randomSource(20261224);
    const pick = (list) => list[Math.floor(random() * list.length)];
    const amount = () => (random() < 0.3 ? 0 : Math.floor(random() ** 3 * 2_000_000));
    const day = () => `2026-${String(1 + Math.floor(random() * 12)).padStart(2, '0')}-${String(1 + Math.floor(random() * 28)).padStart(2, '0')}`;
    const item = () => (random() < 0.4 ? null : { material: pick(['DIAMOND', 'OAK_LOG', 'COOKED_BEEF', 'TOTEM_OF_UNDYING', 'GLASS']), share: Math.round(random() * 1000) / 1000 });
    const partner = () => (random() < 0.3 ? null : { name: pick(['Zed99', 'x_Mara_7', 'Bank 0f Trust', '<b>Corp 3', 'Åsa42']), kind: pick(['PERSONAL', 'BUSINESS']) });
    for (let i = 0; i < 400; i += 1) {
      const ranks = () => 1 + Math.floor(random() ** 2 * 3000);
      const first = day();
      const facts = plainFacts({
        uuid: Array.from({ length: 32 }, () => '0123456789abcdef'[Math.floor(random() * 16)]).join(''),
        name: pick(['Rian_2009', 'steve42', 'Player0ne', 'A1ex']),
        firstSeen: first, lastSeen: pick([first, '2026-12-20', '2026-10-01']),
        txns: Math.floor(random() * 5000), days: Math.floor(random() ** 2 * 320) + 1, paydays: Math.floor(random() * 300), jobTxns: Math.floor(random() * 300),
        in: { total: amount(), wages: amount(), shop: amount(), property: amount(), business: amount(), crime: amount(), jobs: amount(), transfers: amount(), api: amount() },
        out: { total: amount() + 1, shop: amount(), taxes: amount(), fines: amount() },
        taxes: amount(),
        shop: { ownSales: amount(), ownTrades: Math.floor(random() * 400), supplied: amount(), suppliedTrades: Math.floor(random() * 60), spend: amount(), spendTrades: Math.floor(random() * 90) },
        items: { bestSeller: item(), supplied: item(), bought: item() },
        fines: random() < 0.5 ? null : { count: 1 + Math.floor(random() * 9), total: amount() },
        busiestDay: day(), busiestTxns: Math.floor(random() * 200), bestDay: day(), bestDayIncome: amount(),
        streak: Math.floor(random() * 200), streakEnd: pick(['2026-12-20', '2026-07-07']), weekday: pick(['Monday', 'Saturday', null]),
        partners: Math.floor(random() * 40), payee: partner(), payer: partner(),
        cohort: 3000,
        rank: { txns: ranks(), days: ranks(), total: ranks(), wagesAmount: ranks(), wages: ranks(), shop: ranks(), jobs: ranks(), business: ranks(), taxes: ranks(), fines: ranks() },
      });
      const { brief } = buildStory(facts, SEASON);
      const sent = JSON.stringify(brief);
      assert.doesNotMatch(sent, /\d/, `case ${i}: ${sent}`);
      for (const name of [facts.name, facts.payee?.name, facts.payer?.name, facts.uuid]) {
        if (name) assert.ok(!sent.includes(name), `case ${i} carries ${name}`);
      }
    }
  });
});
