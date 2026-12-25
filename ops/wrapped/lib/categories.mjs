// What a recap calls each kind of money movement. This is the story's own
// taxonomy, not the Explorer's (economy-explorer/lib/categories.ts): a recap
// needs "wages" and "bounties", and it needs to know which money is a player's
// carried-over balance so it is not told as income.

/** Rollup plugin keys, lower case, to the category their money is told as. */
const BY_PLUGIN = new Map([
  ['treasury-salary', 'wages'],
  ['chestshop', 'shop'],
  ['realty', 'property'],
  ['realty-auction', 'property'],
  ['griefprevention', 'property'],
  ['griefpreventionui', 'property'],
  ['griefprevgui', 'property'],
  ['businessplugin', 'business'],
  ['business', 'business'],
  ['business-direct-debit', 'business'],
  ['bountyhunters', 'crime'],
  ['democracyrobbery', 'crime'],
  ['homelandsecurity', 'fines'],
  ['exams', 'jobs'],
  ['nightcore', 'jobs'],
  ['customfishing', 'jobs'],
  ['mobstoeggs', 'jobs'],
  ['deluxemenus', 'jobs'],
  ['excellentjobs', 'jobs'],
  ['', 'transfers'],
  ['essentials', 'transfers'],
  ['treasury-pay', 'transfers'],
  ['rest-api', 'api'],
  // The balances carried over when the ledger opened. Money a player already
  // had is not money that came in this season.
  ['treasuryingest', 'opening'],
  // Known keys with no story of their own.
  ['eco', 'other'],
  ['postmanpat', 'other'],
  ['discordutilities', 'other'],
  ['democracypost', 'other'],
  ['discordsrv', 'other'],
]);

/** Treasury's own transfers are payments when the other side is a player or a firm, and bookkeeping otherwise. */
const TREASURY_CORE = new Set(['treasury-core', 'treasury']);

export const CATEGORIES = ['wages', 'shop', 'property', 'business', 'crime', 'jobs', 'transfers', 'api', 'taxes', 'fines', 'other', 'opening', 'internal'];

/**
 * The category of one explorer_rollup_account_day row. The order matters and
 * follows the Explorer: a move between a player's own accounts first, then
 * fines and taxes by tax kind, then the plugin that moved the money.
 */
export function categoryOf({ pluginKey, taxKind, counterpartyType, internal }) {
  if (internal) return 'internal';
  const tax = String(taxKind ?? '').trim().toLowerCase();
  if (tax === 'fine') return 'fines';
  if (tax) return 'taxes';
  const key = String(pluginKey ?? '').trim().toLowerCase();
  if (TREASURY_CORE.has(key)) return counterpartyType === 'PERSONAL' || counterpartyType === 'BUSINESS' ? 'transfers' : 'other';
  return BY_PLUGIN.get(key) ?? 'other';
}

/** False for a plugin key nobody has classified yet; the build reports those so they can be mapped. */
export const isKnownPlugin = (pluginKey) => {
  const key = String(pluginKey ?? '').trim().toLowerCase();
  return TREASURY_CORE.has(key) || BY_PLUGIN.has(key);
};
