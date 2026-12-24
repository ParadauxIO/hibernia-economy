import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  addDays, clip, count, dayMonth, daysBetween, fromCents, hexToUuid, isIsoDay, itemLabel, money, shownName, toCents, usableItem, uuidToHex,
  weekdayOf,
} from '../lib/format.mjs';

test('a name is shown unless it is blank or the placeholder for a player who never logged in', () => {
  assert.equal(shownName('Ada'), 'Ada');
  assert.equal(shownName('  Ada '), 'Ada');
  assert.equal(shownName('.BedrockAda'), '.BedrockAda');
  // 32 hex characters cannot be a real name: the longest is 16, or 17 with a Bedrock prefix.
  assert.equal(shownName('0123456789ABCDEF0123456789ABCDEF'), null);
  assert.equal(shownName('0123456789abcdef0123456789abcdef'), null);
  assert.equal(shownName('0123456789abcdef0123456789abcde'), '0123456789abcdef0123456789abcde', 'one short of a placeholder');
  assert.equal(shownName('0123456789abcdef0123456789abcdeg'), '0123456789abcdef0123456789abcdeg', 'not hex');
  for (const none of ['', '   ', null, undefined, 42]) assert.equal(shownName(none), null);
});

test('long text is cut with an ellipsis, and never through the middle of an emoji', () => {
  assert.equal(clip('short', 10), 'short');
  assert.equal(clip('exactly10!', 10), 'exactly10!');
  assert.equal(clip('eleven chars', 10), 'eleven ch…');
  // Each of these is two UTF-16 units; cutting between them would leave half a character.
  assert.equal(clip('🧱🧱🧱🧱', 3), '🧱🧱…');
  assert.equal(clip('🧱🧱🧱', 3), '🧱🧱🧱');
});

test('amounts from the database become exact cents', () => {
  assert.equal(toCents('1234.50'), 123450);
  assert.equal(toCents('0.07'), 7);
  assert.equal(toCents('12'), 1200);
  assert.equal(toCents('3.5'), 350);
  assert.equal(toCents('-3.50'), -350);
  assert.equal(toCents(null), 0);
  assert.equal(toCents(''), 0);
  // The sum a float would get wrong.
  assert.equal(fromCents(toCents('0.10') + toCents('0.20')), 0.3);
  assert.equal(fromCents(toCents('9007199254740.99')), 9007199254740.99);
});

test('anything that is not a plain amount is refused rather than guessed at', () => {
  for (const bad of ['1e3', 'abc', '1,000.00', '$5', '--1', '1.']) assert.throws(() => toCents(bad), /not a money amount/, bad);
});

test('figures are written without cents and with thousands separators', () => {
  assert.equal(money(1234.4), '$1,234');
  assert.equal(money(1234.5), '$1,235');
  assert.equal(money(0.4), '$0');
  assert.equal(count(1234567), '1,234,567');
});

test('days are UTC days and cross months and years', () => {
  assert.equal(dayMonth('2026-08-14'), '14 August');
  assert.equal(addDays('2026-12-31', 1), '2027-01-01');
  assert.equal(addDays('2026-03-01', -1), '2026-02-28');
  assert.equal(daysBetween('2026-01-01', '2026-12-31'), 364);
  assert.equal(daysBetween('2026-03-10', '2026-03-01'), -9);
  assert.equal(weekdayOf('2026-12-25'), 'Friday');
});

test('only real calendar days in ISO form are accepted', () => {
  assert.equal(isIsoDay('2026-12-24'), true);
  for (const bad of ['2026-02-30', '2026-2-3', '2026-13-01', '24-12-2026', '', 20261224, null]) assert.equal(isIsoDay(bad), false, String(bad));
});

test('item names read as part of a sentence', () => {
  const cases = {
    DIAMOND: 'diamonds', DIAMOND_PICKAXE: 'diamond pickaxes', GLASS: 'glass', COOKED_BEEF: 'cooked beef', TORCH: 'torches',
    CHERRY_LEAVES: 'cherry leaves', HAY_BLOCK: 'hay bales', BOOKSHELF: 'bookshelves', SWEET_BERRIES: 'sweet berries',
    SHULKER_BOX: 'shulker boxes', IRON_INGOT: 'iron ingots', BAKED_POTATO: 'baked potatoes', POPPY: 'poppies', OAK_PLANKS: 'oak planks',
  };
  for (const [material, label] of Object.entries(cases)) assert.equal(itemLabel(material), label);
});

test('only plain vanilla materials may be named, and never a stick', () => {
  assert.equal(usableItem('DIAMOND'), true);
  assert.equal(usableItem('IRON_INGOT'), true);
  // Custom plugin items are logged as a plain stick.
  assert.equal(usableItem('STICK'), false);
  for (const bad of ['paper#banknote', 'minecraft:stone', 'Diamond', 'DIAMOND_', '', undefined, null]) assert.equal(usableItem(bad), false, String(bad));
});

test('UUIDs convert between the stored hex and the dashed form', () => {
  const hex = '0123456789ab4def8123456789abcdef';
  assert.equal(hexToUuid(hex.toUpperCase()), '01234567-89ab-4def-8123-456789abcdef');
  assert.equal(uuidToHex('01234567-89AB-4DEF-8123-456789ABCDEF'), hex);
});
