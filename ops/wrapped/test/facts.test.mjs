import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { Season } from '../lib/facts.mjs';
import { ADA, BRAM, CLEO, EDGE, GHOST, SEASON, SHOP, collect, factsOf, world } from './world.mjs';

const { cohort, players, unknownPlugins } = collect(world());
const ada = factsOf(players, ADA);
const bram = factsOf(players, BRAM);
const cleo = factsOf(players, CLEO);
const shop = factsOf(players, SHOP);
const edge = factsOf(players, EDGE);

/** A one-player season fed with daily rows, for the rules about days and streaks. */
function daily(rows) {
  const season = new Season([{ uuid: 'a'.repeat(32), accountId: 1, name: 'Solo', firstSeen: '2026-01-01', lastSeen: '2026-12-20' }], SEASON);
  for (const [day, txns, inflow = 0] of rows) {
    season.addFlow({ account_id: 1, day, plugin_key: 'essentials', tax_kind: '', counterparty_type: 'PERSONAL', is_internal: 0, inflow: inflow.toFixed(2), outflow: '0.00', txn_count: txns });
  }
  return season.finish(() => null)[0];
}

describe('who gets figures', () => {
  test('only players seen recently enough, with money moving in the season', () => {
    assert.deepEqual(cohort.map((p) => p.name), ['Ada', 'Bram', 'Cleo', 'Dov', 'Finn', 'Shop', 'Edge']);
    // Dov never moved money, and Finn only has the balance he started with.
    assert.deepEqual(players.map((p) => p.name), ['Ada', 'Bram', 'Cleo', 'Shop', 'Edge']);
  });

  test('a player who has never logged in is not one of them, however much money moved on their account', () => {
    const ghost = world().players.find((p) => p.uuid === GHOST);
    assert.match(ghost.name, /^[0-9A-F]{32}$/, 'stored under the placeholder name');
    assert.ok(ghost.lastSeen >= '2026-09-22 00:00:00', 'and recent enough by the date alone');
    assert.equal(cohort.some((p) => p.uuid === GHOST), false);
    assert.equal(factsOf(players, GHOST), undefined);
  });

  test('each player carries the season they were built for', () => {
    for (const p of players) assert.deepEqual(p.season, SEASON);
  });
});

describe('money in and out', () => {
  test('an opening balance is kept apart and is not income, activity or a transaction', () => {
    assert.equal(ada.in.opening, 12000);
    assert.equal(ada.in.total, 10507);
    assert.equal(ada.firstDay, '2026-03-02', 'the day the opening balance landed is not an active day');
    assert.equal(ada.txns, 128);
  });

  test('a move to the player\'s own firm counts as activity but not as money out', () => {
    assert.equal(ada.out.total, 900);
    assert.equal(ada.busiestTxns, 4, 'the internal move is one of the four transactions on 1 October');
  });

  test('income is split by where it came from', () => {
    assert.deepEqual([ada.in.shop, ada.in.wages, ada.in.other], [10000, 500, 7]);
    assert.deepEqual([bram.in.wages, bram.paydays], [4800, 60]);
    assert.deepEqual([bram.out.shop, bram.out.transfers, bram.out.taxes, bram.out.fines, bram.out.total], [11740, 12000, 600, 600, 24940]);
  });

  test('tax is what it cost after refunds', () => {
    assert.equal(bram.taxes, 575);
  });

  test('fines come from the government\'s own record', () => {
    assert.deepEqual(bram.fines, { count: 2, total: 600 });
    assert.equal(ada.fines, null);
  });

  test('money moved by a plugin nobody has classified is reported with its totals', () => {
    assert.deepEqual([...unknownPlugins.entries()], [['mysteryplugin', { rows: 1, inCents: 700, outCents: 0 }]]);
  });
});

describe('days', () => {
  test('active days, the busiest day and the best day', () => {
    assert.deepEqual([ada.days, ada.busiestDay, ada.bestDay, ada.bestDayIncome], [45, '2026-10-01', '2026-10-03', 257]);
    assert.deepEqual([bram.days, bram.busiestDay, bram.busiestTxns], [61, '2026-10-05', 28]);
  });

  test('the longest run of days in a row', () => {
    assert.deepEqual([ada.streak, ada.streakStart, ada.streakEnd], [40, '2026-10-01', '2026-11-09']);
    assert.deepEqual([bram.streak, bram.streakStart, bram.streakEnd], [60, '2026-09-01', '2026-10-30']);
  });

  test('of two runs of the same length the later one is told', () => {
    const solo = daily([['2026-05-01', 1], ['2026-05-02', 1], ['2026-05-03', 1], ['2026-05-10', 1], ['2026-05-11', 1], ['2026-05-12', 1]]);
    assert.deepEqual([solo.streak, solo.streakStart, solo.streakEnd], [3, '2026-05-10', '2026-05-12']);
  });

  test('a run crosses a month end', () => {
    const solo = daily([['2026-04-29', 1], ['2026-04-30', 1], ['2026-05-01', 1], ['2026-05-02', 1]]);
    assert.equal(solo.streak, 4);
  });

  test('ties for the busiest and the best day go to the earlier day', () => {
    const solo = daily([['2026-05-04', 9, 50], ['2026-05-02', 9, 50], ['2026-05-03', 2, 10]]);
    assert.deepEqual([solo.busiestDay, solo.bestDay], ['2026-05-02', '2026-05-02']);
  });

  test('the busiest weekday is by transactions, and a tie goes to the earlier day of the week', () => {
    // 4 May 2026 is a Monday.
    assert.equal(daily([['2026-05-04', 5], ['2026-05-06', 9], ['2026-05-13', 1]]).weekday, 'Wednesday');
    assert.equal(daily([['2026-05-05', 5], ['2026-05-04', 5]]).weekday, 'Monday');
  });

  test('a player with no income has no best day', () => {
    assert.equal(daily([['2026-05-04', 3]]).bestDay, null);
  });
});

describe('shops', () => {
  test('one sale counts for both sides of the till', () => {
    assert.deepEqual([ada.shop.ownSales, ada.shop.ownTrades], [2560, 27], 'Bram\'s diamonds and Cleo\'s bread, at Ada\'s shop');
    assert.deepEqual([bram.shop.spend, bram.shop.spendTrades], [11740, 28], 'including one buy from a shop that belongs to nobody');
    assert.deepEqual([ada.shop.supplied, ada.shop.suppliedTrades], [600, 6]);
    assert.equal(shop.shop.restock, 600, 'what Ada supplied is what Shop paid for stock');
  });

  test('the top item is named with its share of the money', () => {
    assert.deepEqual(ada.items.bestSeller, { material: 'DIAMOND', share: 0.977 });
    assert.deepEqual(ada.items.supplied, { material: 'IRON_INGOT', share: 1 });
    assert.deepEqual(cleo.items.bought, { material: 'BREAD', share: 1 });
  });

  test('when the real top item is a custom one, no item is named at all', () => {
    assert.equal(shop.items.bestSeller, null, 'a runner-up is never dressed up as the best seller');
    assert.equal(bram.items.bought, null);
  });

  test('a top item needs a real share of the money and a real amount', () => {
    const season = new Season([{ uuid: 'b'.repeat(32), accountId: 2, name: 'Solo', firstSeen: '2026-01-01', lastSeen: '2026-12-20' }], SEASON);
    for (let day = 1; day <= 8; day += 1) {
      season.addFlow({ account_id: 2, day: `2026-05-0${day}`, plugin_key: 'chestshop', tax_kind: '', counterparty_type: 'PERSONAL', is_internal: 0, inflow: '0.00', outflow: '10.00', txn_count: 1 });
    }
    const buy = (material, amount) => season.addSales({ customer: 'B'.repeat(32), shop_account_id: 77, direction: 'BUY', ident: material, custom: 0, material, trades: 1, amount });
    // Twelve different items of about the same value: the biggest is under a tenth of the total.
    for (let i = 0; i < 12; i += 1) buy(`ITEM_${'ABCDEFGHIJKL'[i]}`, i === 0 ? '101.00' : '100.00');
    assert.equal(season.finish(() => null)[0].items.bought, null);
  });
});

describe('who they traded with', () => {
  test('the biggest payee and payer are named, and a player\'s own firm is neither', () => {
    assert.deepEqual(ada.payee, { name: 'Old Depot', kind: 'BUSINESS' }, 'not Acme, which is hers and took five times as much');
    assert.deepEqual(ada.payer, { name: 'Bram', kind: 'PERSONAL' });
    assert.deepEqual(bram.payee, { name: '<red>Acme', kind: 'BUSINESS' });
    assert.deepEqual(shop.payee, { name: 'Ada', kind: 'PERSONAL' });
  });

  test('a top partner with no name to show is not replaced by the runner-up', () => {
    // Shop's biggest payer by far has never logged in. Bram, who paid half as much, did not "pay the most".
    assert.equal(shop.payer, null);
    assert.equal(shop.partners, 3, 'they still count as someone Shop traded with');
  });

  test('a partner is named by what can be shown: no placeholder, no blank, no account suffix', () => {
    const payeeNamed = (name) => {
      const season = new Season([{ uuid: 'd'.repeat(32), accountId: 4, name: 'Solo', firstSeen: '2026-01-01', lastSeen: '2026-12-20' }], SEASON);
      season.addFlow({ account_id: 4, day: '2026-05-01', plugin_key: 'essentials', tax_kind: '', counterparty_type: 'PERSONAL', is_internal: 0, inflow: '0.00', outflow: '500.00', txn_count: 1 });
      season.addPair({ account_id: 4, counterparty_id: 70, account_type: 'BUSINESS', inflow: '0.00', outflow: '500.00' }, () => undefined);
      return season.finish(() => name)[0].payee;
    };
    assert.deepEqual(payeeNamed('Bakery Corporate Account'), { name: 'Bakery', kind: 'BUSINESS' });
    assert.deepEqual(payeeNamed('  Bakery  '), { name: 'Bakery', kind: 'BUSINESS' });
    for (const none of [null, '', '   ', ' Corporate Account', 'A3F1'.repeat(8), 'a3f1'.repeat(8)]) {
      assert.equal(payeeNamed(none), null, JSON.stringify(none));
    }
  });

  test('every player or firm they exchanged money with counts as a partner', () => {
    assert.deepEqual([ada.partners, bram.partners, cleo.partners, edge.partners], [4, 3, 1, 1]);
  });

  test('only players and firms are partners, whatever kind of account the row names', () => {
    const season = new Season([{ uuid: 'e'.repeat(32), accountId: 5, name: 'Solo', firstSeen: '2026-01-01', lastSeen: '2026-12-20' }], SEASON);
    season.addFlow({ account_id: 5, day: '2026-05-01', plugin_key: 'essentials', tax_kind: '', counterparty_type: 'PERSONAL', is_internal: 0, inflow: '0.00', outflow: '900.00', txn_count: 3 });
    for (const [other, type] of [[80, 'GOVERNMENT'], [81, 'SYSTEM'], [82, 'PERSONAL']]) {
      season.addPair({ account_id: 5, counterparty_id: other, account_type: type, inflow: '0.00', outflow: other === 82 ? '200.00' : '5000.00' }, () => undefined);
    }
    const solo = season.finish((id) => `account ${id}`)[0];
    assert.equal(solo.partners, 1);
    assert.deepEqual(solo.payee, { name: 'account 82', kind: 'PERSONAL' }, 'not the government, which took far more');
  });

  test('a small payment makes nobody a top payee', () => {
    assert.equal(cleo.payee, null, 'sixty dollars of bread');
  });

  test('a tie goes to the lower account id, so a re-run names the same one', () => {
    const season = new Season([{ uuid: 'c'.repeat(32), accountId: 3, name: 'Solo', firstSeen: '2026-01-01', lastSeen: '2026-12-20' }], SEASON);
    season.addFlow({ account_id: 3, day: '2026-05-01', plugin_key: 'essentials', tax_kind: '', counterparty_type: 'PERSONAL', is_internal: 0, inflow: '0.00', outflow: '1000.00', txn_count: 2 });
    for (const other of [50, 40, 60]) season.addPair({ account_id: 3, counterparty_id: other, account_type: 'PERSONAL', inflow: '0.00', outflow: '500.00' }, () => undefined);
    assert.equal(season.finish((id) => `account ${id}`)[0].payee.name, 'account 40');
  });
});

describe('standing among the players with a recap', () => {
  test('ranks count the players ahead, so ties share a place', () => {
    assert.deepEqual([bram.rank.txns, ada.rank.txns, shop.rank.txns, cleo.rank.txns, edge.rank.txns], [1, 2, 3, 4, 5]);
    assert.deepEqual([bram.rank.wagesAmount, ada.rank.wagesAmount, shop.rank.wagesAmount, cleo.rank.wagesAmount, edge.rank.wagesAmount], [1, 2, 2, 4, 4]);
    assert.deepEqual([ada.rank.total, shop.rank.total, bram.rank.total], [1, 2, 3]);
    assert.deepEqual([bram.rank.fines, ada.rank.fines], [1, 2]);
  });

  test('an employee\'s standing is the better of what they were paid and how often', () => {
    const cohort = [1, 2].map((id) => ({ uuid: String(id).repeat(32), accountId: id, name: `P${id}`, firstSeen: '2026-01-01', lastSeen: '2026-12-20' }));
    const season = new Season(cohort, SEASON);
    const payday = (accountId, day, amount) => season.addFlow({
      account_id: accountId, day, plugin_key: 'treasury-salary', tax_kind: '', counterparty_type: 'GOVERNMENT', is_internal: 0, inflow: amount, outflow: '0.00', txn_count: 1,
    });
    payday(1, '2026-05-01', '1000.00');
    for (let day = 1; day <= 5; day += 1) payday(2, `2026-05-0${day}`, '100.00');
    const [one, two] = season.finish(() => null);
    assert.deepEqual([one.rank.wagesAmount, two.rank.wagesAmount], [1, 2]);
    assert.deepEqual([one.rank.wages, two.rank.wages], [1, 1], 'five small paydays stand as high as one large one');
  });

  test('the first and the last day of the season both count', () => {
    assert.deepEqual([edge.firstDay, edge.shop.spend, edge.shop.spendTrades], ['2026-03-01', 15, 1]);
    assert.deepEqual([cleo.lastDay, cleo.shop.spend, cleo.shop.spendTrades], ['2026-12-20', 60, 2]);
  });

  test('everyone knows how many players they were ranked among', () => {
    for (const p of players) assert.equal(p.cohort, 5);
  });
});

describe('flows staff reversed', () => {
  const flow = (day, plugin, inflow, outflow, txns, extra = {}) => ({
    account_id: 1, day, plugin_key: plugin, tax_kind: '', counterparty_type: 'PERSONAL', is_internal: 0,
    inflow: inflow.toFixed(2), outflow: outflow.toFixed(2), txn_count: txns, ...extra,
  });
  const WRONG = { account: 1, day: '2026-05-03', plugin: 'examplejobs' };
  /** Solo player (account 1) with a payout in error on 3 May and its reversal on 4 May, plus ordinary days. */
  const rows = () => [
    flow('2026-05-01', 'essentials', 20, 0, 2),
    flow('2026-05-02', 'essentials', 30, 0, 3),
    flow('2026-05-03', 'examplejobs', 5000, 0, 400),
    flow('2026-05-03', 'examplejobs', 100, 0, 7, { counterparty_type: 'GOVERNMENT' }),
    flow('2026-05-03', 'essentials', 10, 0, 1),
    flow('2026-05-04', 'examplejobs', 0, 5100, 407),
    flow('2026-05-10', 'essentials', 40, 0, 4),
  ];
  const solo = (exclusions) => {
    const season = new Season([{ uuid: 'a'.repeat(32), accountId: 1, name: 'Solo', firstSeen: '2026-01-01', lastSeen: '2026-12-20' }], SEASON, { exclusions });
    for (const row of rows()) season.addFlow(row);
    return { season, facts: season.finish(() => null)[0] };
  };
  const reversal = { account: 1, day: '2026-05-04', plugin: 'examplejobs' };

  test('left alone, the flows count', () => {
    const { facts } = solo([]);
    assert.deepEqual([facts.txns, facts.days, facts.busiestDay, facts.busiestTxns, facts.in.total, facts.out.total], [824, 5, '2026-05-03', 408, 5200, 5100]);
    assert.equal('excluded' in facts, false);
  });

  test('a dropped flow changes the totals, the transactions and every figure about days', () => {
    const { facts } = solo([WRONG, reversal]);
    assert.deepEqual([facts.txns, facts.in.total, facts.out.total], [10, 100, 0]);
    assert.deepEqual([facts.days, facts.firstDay, facts.lastDay], [4, '2026-05-01', '2026-05-10']);
    assert.deepEqual([facts.busiestDay, facts.busiestTxns, facts.bestDay, facts.bestDayIncome], ['2026-05-10', 4, '2026-05-10', 40]);
    assert.deepEqual([facts.streak, facts.streakStart, facts.streakEnd], [3, '2026-05-01', '2026-05-03']);
    assert.equal(facts.weekday, 'Sunday');
    assert.equal(facts.jobTxns, 0);
    assert.equal(facts.in.jobs, 0);
  });

  test('a day that only held a dropped flow is not an active day', () => {
    const { facts } = solo([reversal]);
    assert.equal(facts.days, 4);
    assert.equal(facts.out.total, 0);
    assert.equal(facts.streak, 3, '1, 2 and 3 May still run together; 4 May is gone');
  });

  test('every row sharing the account, day and plugin is dropped, whatever its counterparty', () => {
    const { facts, season } = solo([WRONG]);
    assert.deepEqual([facts.in.total, facts.out.total, facts.txns], [100, 5100, 417]);
    assert.equal(season.exclusionReport().rows, 2);
  });

  test('matching needs the account, the day and the plugin: a different one is kept', () => {
    for (const miss of [{ ...WRONG, day: '2026-05-05' }, { ...WRONG, plugin: 'otherjobs' }, { ...WRONG, account: 2 }]) {
      const { facts, season } = solo([miss]);
      assert.equal(facts.txns, 824, JSON.stringify(miss));
      assert.equal('excluded' in facts, false);
      assert.deepEqual(season.exclusionReport().matched, [false]);
    }
  });

  test('facts say only how many entries applied, for the players it applied to', () => {
    const { facts } = solo([WRONG, reversal]);
    assert.deepEqual(facts.excluded, { flows: 2 });
    assert.equal(JSON.stringify(facts).includes('examplejobs'), false);
    const apart = new Season(cohort, SEASON, { exclusions: [{ account: 9007, day: '2026-11-04', plugin: 'chestshop' }] });
    for (const row of world().flows) if (cohort.some((p) => p.accountId === row.account_id) && row.day >= SEASON.from && row.day <= SEASON.until) apart.addFlow(row);
    const built = apart.finish(() => null);
    assert.deepEqual(built.filter((p) => p.excluded).map((p) => p.name), ['Shop']);
  });

  test('the report totals what was left out and says which entries matched', () => {
    const { season } = solo([WRONG, reversal, { account: 1, day: '2026-06-01', plugin: 'essentials' }]);
    assert.deepEqual(season.exclusionReport(), {
      rows: 3, inCents: 510_000, outCents: 510_000, txns: 814, flows: 2, players: 1, matched: [true, true, false],
    });
  });

  test('a dropped flow from an unknown plugin is not reported as unknown', () => {
    const season = new Season([{ uuid: 'a'.repeat(32), accountId: 1, name: 'Solo', firstSeen: '2026-01-01', lastSeen: '2026-12-20' }], SEASON,
      { exclusions: [{ account: 1, day: '2026-05-03', plugin: 'brandnew' }] });
    season.addFlow(flow('2026-05-03', 'brandnew', 9, 0, 1));
    season.addFlow(flow('2026-05-04', 'brandnew', 9, 0, 1));
    assert.deepEqual([...season.unknownPlugins.entries()], [['brandnew', { rows: 1, inCents: 900, outCents: 0 }]]);
  });

  test('an entry for an account outside the cohort matches nothing', () => {
    const season = new Season([], SEASON, { exclusions: [WRONG] });
    season.addFlow(flow('2026-05-03', 'examplejobs', 1, 0, 1));
    assert.deepEqual(season.exclusionReport().matched, [false]);
  });
});
