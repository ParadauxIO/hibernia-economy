import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { renderFirm } from '../lib/build.mjs';
import { LIMITS, recapProblem, recapToText } from '../lib/recap.mjs';
import { ACME, BETA, RIVER, TINY, collectFirms, firmFactsOf, firmWorld, plainFirm } from './firm-world.mjs';

const { firms } = collectFirms(firmWorld());
const render = (facts, stored = null) => renderFirm(facts, stored);
const titles = (recap) => recap.screens.map((s) => s.title);
const lines = (recap) => recap.screens.flatMap((s) => s.lines.map((l) => l.map((seg) => seg.t).join('')));

describe('the screens', () => {
  test('a full recap, in the order the data supports', () => {
    assert.deepEqual(titles(render(firmFactsOf(firms, ACME)).recap), [
      'Your firm\'s 2026 Wrapped', 'Money in', 'Money out', 'Shops', 'Customers and partners', 'Your team', 'Market Leader']);
  });

  test('a screen is left out when there is nothing to put on it', () => {
    assert.deepEqual(titles(render(firmFactsOf(firms, BETA)).recap).includes('Shops'), false);
    assert.deepEqual(titles(render(firmFactsOf(firms, RIVER)).recap), ['Your firm\'s 2026 Wrapped', 'Money in', 'Money out', 'The Clearing House']);
  });

  test('a short recap is the opening and the finale', () => {
    assert.deepEqual(titles(render(firmFactsOf(firms, TINY)).recap), ['Your firm\'s 2026 Wrapped', 'New Venture']);
  });

  test('every recap is within the plugin\'s limits', () => {
    for (const f of firms) assert.equal(recapProblem(render(f).recap), null);
  });

  test('a firm name is literal text and a long one is cut short', () => {
    const acme = lines(render(firmFactsOf(firms, ACME)).recap);
    assert.ok(acme.some((l) => l.includes('<red>Acme Goods')));
    const long = render(plainFirm({ name: 'x'.repeat(250) })).recap;
    assert.ok(long.screens[0].lines[0].every((seg) => seg.t.length <= LIMITS.text));
    assert.ok(lines(long)[0].endsWith('….'));
  });

  test('the voice is "your firm", never "you" for the firm\'s money and never "player"', () => {
    for (const f of firms) {
      const text = recapToText(render(f).recap);
      assert.doesNotMatch(text, /\bplayer's|\byour account\b|\byour shops\b|\bpersonal account\b/i);
      assert.doesNotMatch(text, /Treasury/);
    }
  });

  test('deposits are labelled and flagged as not sales', () => {
    const text = recapToText(render(firmFactsOf(firms, ACME)).recap);
    assert.match(text, /Deposits and payments from players: \$12,000/);
    assert.match(text, /Deposits by your team are not sales/);
  });

  test('the deposits note points at the Shops screen only when there is one', () => {
    for (const f of firms) {
      const recap = render(f).recap;
      const pointer = lines(recap).some((l) => l.includes('Shop sales are on the Shops screen'));
      assert.equal(pointer, titles(recap).includes('Shops'), f.name);
    }
    assert.ok(lines(render(firmFactsOf(firms, ACME)).recap).some((l) => l.includes('Shop sales are on the Shops screen')));
  });

  test('the biggest customer and supplier are named, and the team is said not to count', () => {
    const text = recapToText(render(firmFactsOf(firms, ACME)).recap);
    assert.match(text, /Cass paid your firm the most/);
    assert.match(text, /Your firm paid the most to Beta Supplies/);
    assert.match(text, /Your own team is not counted/);
  });

  test('the team screen gives counts, never names', () => {
    const team = render(firmFactsOf(firms, ACME)).recap.screens.find((s) => s.title === 'Your team');
    assert.deepEqual(team.lines.map((l) => l.map((seg) => seg.t).join('')), [
      'Your firm has 2 employees at the moment.', '1 of them joined this season.', '$3,400 was paid into employees\' own accounts.']);
    assert.doesNotMatch(JSON.stringify(team), /Wren|Olive|Fern/);
  });

  test('standings are named only for the top, and say what they are among', () => {
    const finale = lines(render(firmFactsOf(firms, ACME)).recap);
    assert.ok(finale.includes('#1 among firms for chest-shop sales'));
    assert.ok(finale.includes('Out of 4 firms with a 2026 Wrapped.'));
    const plain = lines(render(plainFirm()).recap);
    assert.equal(plain.some((l) => l.startsWith('#')), false);
    assert.equal(plain.some((l) => l.startsWith('Out of')), false);
  });

  test('the AI note appears only when a model wrote a line', () => {
    assert.equal(lines(render(firmFactsOf(firms, ACME)).recap).some((l) => /AI/.test(l)), false);
  });
});
