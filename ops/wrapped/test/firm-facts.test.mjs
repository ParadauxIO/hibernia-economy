import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { FirmSeason } from '../lib/firm-facts.mjs';
import { ACME, BETA, RIVER, TINY, collectFirms, firmFactsOf, firmWorld } from './firm-world.mjs';

const { firms, unknownPlugins } = collectFirms(firmWorld());
const acme = firmFactsOf(firms, ACME);

describe('which firms get figures', () => {
  test('firms that are not archived and moved money during the season', () => {
    assert.deepEqual(firms.map((f) => f.firmId), [ACME, BETA, RIVER, TINY]);
  });

  test('an archived firm, a firm with only its opening balance and a firm whose account was unlinked before the season get none', () => {
    for (const id of [805, 806, 807]) assert.equal(firmFactsOf(firms, id), undefined, `firm ${id}`);
  });

  test('every firm is ranked among the others', () => {
    assert.ok(firms.every((f) => f.cohort === 4));
    assert.equal(acme.rank.shop, 1);
    assert.equal(firmFactsOf(firms, BETA).rank.shop, 2, 'firms with no shop sales tie behind the one that has them');
  });
});

describe('one firm\'s money', () => {
  test('only the days an account was linked count, and only the firm\'s own accounts', () => {
    assert.equal(acme.accounts, 2);
    // 40 days of shop money, 11 other days on the main account and one internal day on the reserve; the July row and the February row are outside.
    assert.equal(acme.days, 41);
    assert.equal(acme.in.shop, 10000);
  });

  test('deposits and payments with players are not shop money', () => {
    assert.equal(acme.in.players, 12000, 'the owner\'s $5,000 and the $7,000 payment logged with no plugin');
    assert.equal(acme.out.players, 3800);
    assert.equal(acme.in.shop, 10000);
  });

  test('the opening balance is not income', () => {
    assert.equal(acme.in.opening, 20000);
    assert.equal(acme.in.other, 3);
    assert.equal(acme.in.total, 22023, 'shop, players and other; not the opening balance, and not the move between the firm\'s own accounts');
  });

  test('a move between the firm\'s own accounts is in neither direction', () => {
    assert.equal(acme.out.total, 4150, 'no $1,000 for the move to the reserve account');
  });

  test('taxes are net of refunds, and fines are their own figure', () => {
    assert.deepEqual([acme.out.taxes, acme.taxes, acme.out.fines], [250, 230, 100]);
  });

  test('plugins nobody has classified are reported, and the empty key is not one of them', () => {
    assert.deepEqual([...unknownPlugins.keys()], ['mysteryplugin']);
  });

  test('Treasury\'s government payouts are money in, and what went to the government through Treasury is "other" out', () => {
    const beta = firmFactsOf(firms, BETA);
    assert.equal(beta.in.government, 800);
    assert.equal(beta.in.total, 6200);
    assert.deepEqual([beta.out.other, beta.out.government], [50, undefined]);
  });

  test('a bank\'s money is API money', () => {
    const river = firmFactsOf(firms, RIVER);
    assert.deepEqual([river.in.api, river.out.api, river.in.total], [500000, 480000, 500000]);
  });
});

describe('shops', () => {
  test('sales come from the sale log, for the firm\'s accounts and for the days they were linked', () => {
    assert.deepEqual(acme.shop, { ownSales: 2560, ownTrades: 27, customers: 3, restock: 1500, restockTrades: 6 });
    assert.deepEqual(acme.items.bestSeller.material, 'DIAMOND');
  });

  test('a personal shop\'s sale and sales outside the season are not the firm\'s', () => {
    assert.equal(firmFactsOf(firms, BETA).shop.ownTrades, 0);
  });
});

describe('customers, suppliers and the team', () => {
  test('the proprietor and the people who work there are the team, not customers or suppliers', () => {
    assert.deepEqual(acme.payer, { name: 'Cass', kind: 'PERSONAL' });
    assert.equal(acme.partners, 3, 'Cass, Beta Supplies and the bank bot; not Olive, Wren or Fern, and not the firm\'s own reserve account');
  });

  test('a supplier that is a firm is named by the firm\'s name, and a payment below the floor names nobody', () => {
    assert.deepEqual(acme.payee, { name: 'Beta Supplies', kind: 'BUSINESS' });
    assert.equal(firmFactsOf(firms, TINY).payer, null);
  });

  test('money paid into employees\' own accounts, past and present, other than the proprietor', () => {
    assert.deepEqual(acme.staff, { paid: 3400, people: 2 });
  });

  test('current employees, and how many of them joined this season', () => {
    assert.deepEqual(acme.team, { employees: 2, joined: 1 });
    assert.deepEqual(firmFactsOf(firms, RIVER).team, { employees: 0, joined: 0 });
  });
});

describe('--exclude', () => {
  test('leaves out a daily flow of a firm account as if neither side had occurred, and reports it', () => {
    const left = collectFirms(firmWorld(), undefined, { exclusions: [{ account: 7101, day: '2026-10-02', plugin: 'BusinessPlugin' }] });
    const facts = firmFactsOf(left.firms, ACME);
    assert.equal(facts.in.players, 7000, 'the $5,000 on that day is gone; the $7,000 on another day is not');
    assert.deepEqual(facts.excluded, { flows: 1 });
    assert.deepEqual(left.excluded.matched, [true]);
    assert.equal(left.excluded.inCents, 500000);
    assert.equal(firmFactsOf(left.firms, BETA).excluded, undefined);
  });
});

describe('an account that changed firm during the season', () => {
  const season = { edition: 2026, from: '2026-03-01', until: '2026-12-20', eligibleDays: 90, fullStoryDays: 7 };
  const firm = (firmId, from, to, extra = {}) => ({ firmId, name: `Firm ${firmId}`, createdAt: '2026-01-01', proprietorAccount: null, accounts: [{ accountId: 500, from, to }], ...extra });
  const flow = (day, inflow) => ({ account_id: 500, day, plugin_key: 'BusinessPlugin', tax_kind: '', counterparty_type: 'PERSONAL', is_internal: 0, inflow, outflow: '0.00', txn_count: 1 });
  const sale = (account, trades) => ({ customer: 'AA', shop_account_id: account, direction: 'BUY', ident: 'BREAD', custom: 0, material: 'BREAD', trades, amount: `${trades * 10}.00` });
  const build = () => {
    const season2 = new FirmSeason([firm(1, '2026-01-01', '2026-06-30'), firm(2, '2026-07-01', null)], season);
    season2.addFlow(flow('2026-06-30', '100.00'));
    season2.addFlow(flow('2026-07-01', '200.00'));
    season2.addFlow(flow('2026-08-01', '300.00'));
    season2.addSales(sale(500, 2), '2026-06-15');
    season2.addSales(sale(500, 3), '2026-09-15');
    season2.addPair({ account_id: 500, counterparty_id: 600, account_type: 'PERSONAL', inflow: '20000.00', outflow: '0.00' });
    return season2.finish(() => 'Cass');
  };

  test('each firm gets the days it held the account, and nobody gets them twice', () => {
    const [one, two] = build();
    assert.deepEqual([one.firmId, one.in.players, one.days], [1, 100, 1]);
    assert.deepEqual([two.firmId, two.in.players, two.days], [2, 500, 2]);
  });

  test('sales go to the firm that held the account on the day', () => {
    const [one, two] = build();
    assert.deepEqual([one.shop.ownTrades, two.shop.ownTrades], [2, 3]);
  });

  test('a month of counterparties goes to the firm that held the account last', () => {
    const [one, two] = build();
    assert.deepEqual([one.partners, two.partners], [0, 1]);
    assert.equal(two.payer.name, 'Cass');
  });
});
