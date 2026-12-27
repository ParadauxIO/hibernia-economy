import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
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
    assert.equal(acme.in.players, 5000);
    assert.equal(acme.out.players, 3800);
    assert.equal(acme.in.shop, 10000);
  });

  test('the opening balance is not income, and the empty plugin key is "other"', () => {
    assert.equal(acme.in.opening, 20000);
    assert.equal(acme.in.other, 7003);
    assert.equal(acme.in.total, 22023, 'shop, players and other; not the opening balance, and not the move between the firm\'s own accounts');
  });

  test('a move between the firm\'s own accounts is in neither direction', () => {
    assert.equal(acme.out.total, 4150, 'no $1,000 for the move to the reserve account');
  });

  test('taxes are net of refunds, and fines are their own figure', () => {
    assert.deepEqual([acme.out.taxes, acme.taxes, acme.out.fines], [250, 230, 100]);
  });

  test('plugins nobody has classified are reported, with the empty key among them', () => {
    assert.deepEqual([...unknownPlugins.keys()].sort(), ['', 'mysteryplugin']);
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
    assert.equal(facts.in.players, 0);
    assert.deepEqual(facts.excluded, { flows: 1 });
    assert.deepEqual(left.excluded.matched, [true]);
    assert.equal(left.excluded.inCents, 500000);
    assert.equal(firmFactsOf(left.firms, BETA).excluded, undefined);
  });
});
