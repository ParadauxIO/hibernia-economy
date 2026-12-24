import assert from 'node:assert/strict';
import { test } from 'node:test';
import { CATEGORIES, categoryOf, isKnownPlugin } from '../lib/categories.mjs';

const of = (pluginKey, more = {}) => categoryOf({ pluginKey, taxKind: '', counterpartyType: '', internal: false, ...more });

test('a move between a player\'s own accounts is internal whatever moved it', () => {
  assert.equal(of('chestshop', { internal: true }), 'internal');
  assert.equal(of('treasury', { internal: true, taxKind: 'fine' }), 'internal');
});

test('the tax kind decides before the plugin does', () => {
  assert.equal(of('treasury', { taxKind: 'fine' }), 'fines');
  assert.equal(of('treasury', { taxKind: 'income' }), 'taxes');
  assert.equal(of('ChestShop', { taxKind: 'sales' }), 'taxes');
  assert.equal(of('business', { taxKind: ' Corporate ' }), 'taxes');
});

test('Treasury\'s own transfers are payments only between players and firms', () => {
  assert.equal(of('treasury-core', { counterpartyType: 'PERSONAL' }), 'transfers');
  assert.equal(of('treasury-core', { counterpartyType: 'BUSINESS' }), 'transfers');
  assert.equal(of('treasury-core', { counterpartyType: 'GOVERNMENT' }), 'other');
  assert.equal(of('Treasury', { counterpartyType: 'SYSTEM' }), 'other');
});

test('plugins map to the category their money is told as, whatever the case', () => {
  assert.equal(of('ChestShop'), 'shop');
  assert.equal(of('treasury-salary'), 'wages');
  assert.equal(of('BountyHunters'), 'crime');
  assert.equal(of('ExcellentJobs'), 'jobs');
  assert.equal(of('realty-auction'), 'property');
  assert.equal(of('rest-api'), 'api');
  assert.equal(of(''), 'transfers');
  assert.equal(of(null), 'transfers');
});

test('the balance carried over when the ledger opened has its own category', () => {
  assert.equal(of('TreasuryIngest'), 'opening');
});

test('a plugin nobody has classified is "other" and is reported as unknown', () => {
  assert.equal(of('mysteryplugin'), 'other');
  assert.equal(isKnownPlugin('mysteryplugin'), false);
  // Known keys that are deliberately "other" are not reported.
  assert.equal(of('eco'), 'other');
  assert.equal(isKnownPlugin('eco'), true);
  assert.equal(isKnownPlugin('Treasury-Core'), true);
});

test('every category a row can get is a declared one', () => {
  const keys = ['', 'chestshop', 'treasury-salary', 'realty', 'business', 'bountyhunters', 'homelandsecurity', 'exams', 'rest-api', 'treasuryingest', 'eco', 'x'];
  for (const key of keys) assert.ok(CATEGORIES.includes(of(key)), key);
});
