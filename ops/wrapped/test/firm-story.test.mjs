import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { buildFirmStory, firmPersona, firmRankings, firmScale, deriveFirm } from '../lib/firm-story.mjs';
import { ACME, BETA, RIVER, SEASON, TINY, collectFirms, firmFactsOf, firmWorld, plainFirm } from './firm-world.mjs';

const { firms } = collectFirms(firmWorld());
const story = (overrides) => buildFirmStory(plainFirm(overrides), SEASON);
const persona = (overrides) => story(overrides).who.title;

describe('personas', () => {
  test('the fixture\'s firms', () => {
    const titles = Object.fromEntries([ACME, BETA, RIVER, TINY].map((id) => [id, buildFirmStory(firmFactsOf(firms, id), SEASON).who.title]));
    assert.deepEqual(titles, { [ACME]: 'Market Leader', [BETA]: 'Steady Operator', [RIVER]: 'The Clearing House', [TINY]: 'New Venture' });
  });

  test('a short history is a new venture in the first month and a quiet operator otherwise', () => {
    assert.equal(persona({ days: 3, createdAt: '2026-12-01' }), 'New Venture');
    assert.equal(persona({ days: 3 }), 'Quiet Operator');
  });

  test('a shop needs twenty sales and $1,000 behind it', () => {
    assert.equal(persona({ shop: { ownTrades: 19, ownSales: 5000 } }), 'Steady Operator');
    assert.equal(persona({ shop: { ownTrades: 40, ownSales: 999 } }), 'Steady Operator');
    assert.equal(persona({ shop: { ownTrades: 40, ownSales: 1000 } }), 'Main Street Merchant');
    assert.equal(persona({ shop: { ownTrades: 40, ownSales: 1000 }, rank: { shop: 3 } }), 'Market Leader');
  });

  test('payroll needs $1,000 and a quarter of what went out', () => {
    assert.equal(persona({ staff: { paid: 900 }, out: { total: 1000 } }), 'Steady Operator');
    assert.equal(persona({ staff: { paid: 2000 }, out: { total: 9000 } }), 'Steady Operator');
    assert.equal(persona({ staff: { paid: 2000 }, out: { total: 8000 } }), 'Pay Day Provider');
  });

  test('money that mostly passed through the REST API is a clearing house, even for a firm with a good shop', () => {
    const bank = { in: { total: 100_000, api: 90_000 }, out: { total: 90_000, api: 80_000 }, shop: { ownTrades: 400, ownSales: 40_000 } };
    assert.equal(persona(bank), 'The Clearing House');
    assert.equal(persona({ ...bank, in: { total: 100, api: 90 }, out: { total: 90, api: 80 } }), 'Main Street Merchant', 'below $10,000 it is only a small firm');
  });

  test('a firm that deals with many players and firms is well connected', () => {
    assert.equal(persona({ partners: 24 }), 'Steady Operator');
    assert.equal(persona({ partners: 25 }), 'Well Connected');
  });

  test('deposits are never what a persona stands on', () => {
    assert.equal(persona({ in: { total: 5_000_000, players: 5_000_000 }, out: { total: 4_000_000, players: 4_000_000 } }), 'Steady Operator');
  });
});

describe('scale and standing', () => {
  test('a firm is tiny on one day, small on a short history and otherwise by its rank', () => {
    assert.equal(firmScale(deriveFirm(plainFirm({ days: 1 }), SEASON)), 'tiny');
    assert.equal(firmScale(deriveFirm(plainFirm({ days: 3 }), SEASON)), 'small');
    assert.equal(firmScale(deriveFirm(plainFirm({ rank: { txns: 10 } }), SEASON)), 'huge');
    assert.equal(firmScale(deriveFirm(plainFirm(), SEASON)), 'moderate');
  });

  test('only the top ten and the top one per cent are mentioned', () => {
    const p = deriveFirm(plainFirm({ shop: { ownSales: 9000, customers: 40 }, staff: { paid: 5000 }, rank: { shop: 10, customers: 11, staff: 4, days: 11 } }), SEASON);
    assert.deepEqual(firmRankings(p, SEASON).map((r) => [r.label, r.tier]), [['payments to employees', 'top-ten'], ['chest-shop sales', 'top-ten']]);
    const none = deriveFirm(plainFirm({ shop: { ownSales: 9000 }, rank: { shop: 11 } }), SEASON);
    assert.deepEqual(firmRankings(none, SEASON), []);
    const percent = deriveFirm(plainFirm({ cohort: 2000, shop: { ownSales: 9000 }, rank: { shop: 20 } }), SEASON);
    assert.deepEqual(firmRankings(percent, SEASON).map((r) => r.tier), ['top-one-percent']);
  });

  test('nothing is ranked for no money, so a firm with no shop is not "#1" for it', () => {
    const p = deriveFirm(plainFirm({ rank: { shop: 1, customers: 1, staff: 1 } }), SEASON);
    assert.deepEqual(firmRankings(p, SEASON), []);
  });
});

describe('what a model may be told', () => {
  const all = [...firms.map((f) => buildFirmStory(f, SEASON)), story({ shop: { ownTrades: 40, ownSales: 4000, customers: 9 }, partners: 30, staff: { paid: 2000 }, team: { employees: 4, joined: 2 }, payer: { name: 'Cass', kind: 'PERSONAL' } })];

  test('a brief holds no digit and no name', () => {
    for (const s of all) {
      const text = JSON.stringify(s.brief);
      assert.doesNotMatch(text, /\d/, s.who.title);
      assert.doesNotMatch(text, /Acme|Cass|Beta|River|Tiny|Quill/);
    }
  });

  test('a firm with no shop is told so, and gets no shop placeholders', () => {
    const s = story();
    assert.match(s.brief.details.shop_role, /no chest shops/);
    assert.deepEqual(Object.keys(s.ph).filter((name) => /shop|seller|restock/.test(name)), []);
  });

  test('a clearing house is never offered the total as a figure, and is told not to boast', () => {
    const s = buildFirmStory(firmFactsOf(firms, RIVER), SEASON);
    assert.equal('money_in' in s.ph, false);
    assert.ok(s.brief.about_the_firm.some((line) => /passed through or was handled/.test(line)));
  });

  test('when most of the money in was deposits the model is told it is not revenue', () => {
    const s = story({ in: { total: 5000, players: 4000 } });
    assert.ok(s.brief.about_the_firm.some((line) => /never call it revenue/.test(line)));
    assert.match(s.ph.money_in.desc, /not sales or revenue/);
  });

  test('every placeholder\'s kind is read off its description', () => {
    const s = all.at(-1);
    assert.equal(s.ph.shop_sales.kind, 'amount');
    assert.equal(s.ph.employees.kind, 'count');
    assert.equal(s.ph.top_customer.kind, 'name');
    assert.equal(s.ph.favourite_weekday.kind, 'weekday');
  });

  test('counts are only offered from two upwards, so a line never reads "1 employees"', () => {
    assert.equal('employees' in story({ team: { employees: 1 } }).ph, false);
    assert.equal('employees' in story({ team: { employees: 2 } }).ph, true);
    assert.equal('new_hires' in story({ team: { joined: 1 } }).ph, false);
  });

  test('the same firm always gets the same tone', () => {
    assert.equal(story().brief.angle, story().brief.angle);
  });
});
