// What a firm's recap calls each kind of money movement. A firm's accounts see
// different traffic from a player's: deposits and withdrawals by the people who
// work there, payments from customers, bank and bot payments through the REST
// API, and transfers between the firm's own accounts. The rollup cannot tell an
// owner's deposit from a customer's payment (the Business plugin logs both as
// "BusinessPlugin" against a player), so all of it is told as money moving with
// players and is never called revenue. Sales are counted from the chest-shop log.

const BY_PLUGIN = new Map([
  ['chestshop', 'shop'],
  ['realty', 'property'],
  ['realty-auction', 'property'],
  ['griefprevention', 'property'],
  ['griefpreventionui', 'property'],
  ['griefprevgui', 'property'],
  ['treasury-salary', 'wages'],
  ['rest-api', 'api'],
  // The balances carried over when the ledger opened are not money that came in this season.
  ['treasuryingest', 'opening'],
  ['business-direct-debit', 'other'],
  ['eco', 'other'],
  ['postmanpat', 'other'],
  ['discordutilities', 'other'],
  ['democracypost', 'other'],
  ['discordsrv', 'other'],
]);

/** Plugins whose money moves between people and firms; where it goes depends on who is on the other side. */
// The empty key is a player's payment to a business logged without a plugin ("Payment from <player> to business <X>"),
// so it is told exactly as the Business plugin's is.
const PAYMENT_PLUGINS = new Set(['', 'businessplugin', 'business', 'treasury-core', 'treasury', 'treasury-pay', 'essentials']);
const TREASURY_CORE = new Set(['treasury-core', 'treasury']);

export const FIRM_CATEGORIES = ['shop', 'players', 'firms', 'api', 'property', 'wages', 'government', 'taxes', 'fines', 'other', 'opening', 'internal'];

/**
 * The category of one explorer_rollup_account_day row of a firm's account.
 * A move between two accounts of the same firm is internal, and the rollup has
 * already marked those (is_internal).
 */
export function firmCategoryOf({ pluginKey, taxKind, counterpartyType, internal }) {
  if (internal) return 'internal';
  const tax = String(taxKind ?? '').trim().toLowerCase();
  if (tax === 'fine') return 'fines';
  if (tax) return 'taxes';
  const key = String(pluginKey ?? '').trim().toLowerCase();
  // Shop tax and business tax are paid to the government whether or not the rollup names a tax kind.
  if ((key === 'chestshop' || key === 'business') && counterpartyType === 'GOVERNMENT') return 'taxes';
  if (BY_PLUGIN.has(key)) return BY_PLUGIN.get(key);
  // Treasury's own transfers from the government are payouts (grants, reserve withdrawals). Only the money in is told as
  // such: FirmSeason counts what Treasury sent the other way as "other".
  if (TREASURY_CORE.has(key) && counterpartyType === 'GOVERNMENT') return 'government';
  if (PAYMENT_PLUGINS.has(key)) {
    if (counterpartyType === 'PERSONAL') return 'players';
    if (counterpartyType === 'BUSINESS') return 'firms';
  }
  return 'other';
}

/** False for a plugin key nobody has classified; the build reports those so they can be mapped. */
export const isKnownFirmPlugin = (pluginKey) => {
  const key = String(pluginKey ?? '').trim().toLowerCase();
  return BY_PLUGIN.has(key) || PAYMENT_PLUGINS.has(key);
};
