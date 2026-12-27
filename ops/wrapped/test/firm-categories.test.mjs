import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { firmCategoryOf, isKnownFirmPlugin } from '../lib/firm-categories.mjs';

const category = (pluginKey, counterpartyType = '', more = {}) => firmCategoryOf({ pluginKey, taxKind: more.tax ?? '', counterpartyType, internal: Boolean(more.internal) });

describe('what a firm\'s money is told as', () => {
  test('a move between a firm\'s own accounts is internal whatever plugin made it', () => {
    assert.equal(category('BusinessPlugin', 'BUSINESS', { internal: true }), 'internal');
    assert.equal(category('Treasury-Core', 'BUSINESS', { internal: true }), 'internal');
  });

  test('the Business plugin\'s moves with a player are money with players, never shop money or revenue', () => {
    assert.equal(category('BusinessPlugin', 'PERSONAL'), 'players');
    assert.equal(category('Treasury-Core', 'PERSONAL'), 'players');
  });

  test('payments with another firm are told as such only when the rollup did not mark them internal', () => {
    assert.equal(category('BusinessPlugin', 'BUSINESS'), 'firms');
    assert.equal(category('Treasury-Core', 'BUSINESS'), 'firms');
  });

  test('the balance carried over when the ledger opened is opening money', () => {
    assert.equal(category('TreasuryIngest', 'GOVERNMENT'), 'opening');
  });

  test('bank and bot traffic through the REST API is its own category', () => {
    for (const type of ['PERSONAL', 'BUSINESS', 'GOVERNMENT']) assert.equal(category('rest-api', type), 'api');
  });

  test('shop tax and business tax are taxes even without a tax kind, and fines and tax kinds win over the plugin', () => {
    assert.equal(category('ChestShop', 'GOVERNMENT'), 'taxes');
    assert.equal(category('business', 'GOVERNMENT'), 'taxes');
    assert.equal(category('ChestShop', 'SYSTEM'), 'shop');
    assert.equal(category('ChestShop', 'PERSONAL'), 'shop');
    assert.equal(category('treasury', 'GOVERNMENT', { tax: 'fine' }), 'fines');
    assert.equal(category('BusinessPlugin', 'GOVERNMENT', { tax: 'income' }), 'taxes');
  });

  test('Treasury\'s transfers from the government are government payments, and anything unclassified is "other"', () => {
    assert.equal(category('Treasury-Core', 'GOVERNMENT'), 'government');
    assert.equal(category('Treasury-Core', 'SYSTEM'), 'other');
    assert.equal(category('mysteryplugin', 'PERSONAL'), 'other');
  });

  test('the empty plugin key is a player\'s payment to a business, told like the Business plugin\'s, and is not unknown', () => {
    assert.equal(category('', 'PERSONAL'), 'players');
    assert.equal(category('', 'BUSINESS'), 'firms');
    assert.equal(category('', 'GOVERNMENT'), 'other');
    assert.equal(isKnownFirmPlugin(''), true);
    assert.equal(isKnownFirmPlugin('mysteryplugin'), false);
    for (const key of ['BusinessPlugin', 'ChestShop', 'rest-api', 'TreasuryIngest', 'business', 'Treasury-Core']) assert.equal(isKnownFirmPlugin(key), true, key);
  });
});
