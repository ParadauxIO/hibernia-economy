// How Treasury Wrapped writes figures, dates and item names. Pure functions only.

const DAY_MS = 86_400_000;

/** "1,234". Counts are whole numbers. */
export const count = (n) => Math.round(n).toLocaleString('en-US');

/** "$1,234". A recap shows season totals, so cents would only be noise. */
export const money = (n) => `$${Math.round(n).toLocaleString('en-US')}`;

const utc = (iso) => Date.parse(`${iso}T00:00:00Z`);

/** "14 August" for 2026-08-14. */
export const dayMonth = (iso) =>
  new Date(utc(iso)).toLocaleDateString('en-GB', { day: 'numeric', month: 'long', timeZone: 'UTC' });

/** Whole days from one ISO day to another; negative when `b` is earlier. */
export const daysBetween = (a, b) => Math.round((utc(b) - utc(a)) / DAY_MS);

export const addDays = (iso, days) => new Date(utc(iso) + days * DAY_MS).toISOString().slice(0, 10);

export const isIsoDay = (value) =>
  typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value) && !Number.isNaN(utc(value))
  && new Date(utc(value)).toISOString().slice(0, 10) === value;

const WEEKDAYS = ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'];
export const weekdayOf = (iso) => WEEKDAYS[new Date(utc(iso)).getUTCDay()];

/**
 * A DECIMAL(19,2) as the driver returns it ("1234.50") in whole cents. Sums stay
 * exact in cents far beyond any balance on the server; floats would drift.
 */
export function toCents(value) {
  if (value === null || value === undefined || value === '') return 0;
  const text = String(value).trim();
  const match = /^(-?)(\d+)(?:\.(\d{1,2})\d*)?$/.exec(text);
  if (!match) throw new Error(`not a money amount: ${text.slice(0, 20)}`);
  const cents = Number(match[2]) * 100 + Number((match[3] ?? '').padEnd(2, '0'));
  return match[1] ? -cents : cents;
}

export const fromCents = (cents) => Math.round(cents) / 100;

// Item names are shown the way a sentence needs them: lower case, and plural
// unless the word has no plural.
const NO_PLURAL = new Set(['glass', 'leather', 'netherrack', 'gunpowder', 'bread', 'beef', 'wheat', 'sand', 'dirt', 'cobblestone',
  'sandstone', 'sculk', 'sugar', 'bamboo', 'paper', 'redstone', 'glowstone', 'quartz', 'wool', 'concrete', 'terracotta', 'coal',
  'charcoal', 'salmon', 'cod', 'chicken', 'mutton', 'porkchop', 'rabbit', 'iron', 'gold', 'copper', 'scrap', 'elytra', 'obsidian',
  'gravel', 'clay', 'stone', 'deepslate', 'granite', 'diorite', 'andesite', 'tuff', 'basalt', 'ice', 'snow', 'flint', 'string', 'kelp',
  'moss', 'mud', 'podzol', 'mycelium', 'cane', 'wart', 'meal', 'dye', 'lazuli', 'prismarine', 'purpur', 'wood', 'hyphae', 'lichen',
  'powder', 'dust', 'debris', 'flesh', 'honeycomb', 'calcite', 'blackstone', 'grass', 'cactus', 'tnt', 'leggings', 'boots', 'shears',
  'stairs', 'planks', 'bricks', 'beans', 'seeds', 'leaves', 'vines', 'roots', 'tiles', 'bars']);
const ITEM_LABELS = {
  HAY_BLOCK: 'hay bales', TOTEM_OF_UNDYING: 'totems of undying', BOOKSHELF: 'bookshelves', CHISELED_BOOKSHELF: 'chiseled bookshelves',
};

/** "DIAMOND_PICKAXE" becomes "diamond pickaxes". */
export function itemLabel(material) {
  if (ITEM_LABELS[material]) return ITEM_LABELS[material];
  const words = material.toLowerCase().split('_');
  const last = words.at(-1);
  let plural = last;
  if (!NO_PLURAL.has(last)) {
    if (/(ss|x|z|ch|sh)$/.test(last)) plural = `${last}es`;
    else if (/[^aeiou]y$/.test(last)) plural = `${last.slice(0, -1)}ies`;
    else if (/(potato|tomato|torch)$/.test(last)) plural = `${last}es`;
    else if (!last.endsWith('s')) plural = `${last}s`;
  }
  return [...words.slice(0, -1), plural].join(' ');
}

/**
 * Whether a material may be named in a recap. Only plain vanilla material names
 * pass: custom plugin items (fishing gear, splints) are logged as a plain STICK
 * with item_custom = 0, so a stick is never anybody's "top item".
 */
export const usableItem = (material) => typeof material === 'string' && /^[A-Z]+(_[A-Z]+)*$/.test(material) && material !== 'STICK';

/**
 * A name as it may be shown, or null when there is none to show. A player whose
 * name Treasury has never recorded is stored under the 32 hex characters of
 * their UUID (see V17) until they next log in, and that is not a name.
 */
export function shownName(name) {
  const text = typeof name === 'string' ? name.trim() : '';
  return text && !/^[0-9a-f]{32}$/i.test(text) ? text : null;
}

/** `text` cut to at most `max` characters with an ellipsis, never through the middle of an emoji. */
export function clip(text, max) {
  const characters = Array.from(text);
  return characters.length > max ? `${characters.slice(0, max - 1).join('')}…` : text;
}

/** "a3f1…" (32 hex characters) as a dashed UUID. */
export function hexToUuid(hex) {
  const h = hex.toLowerCase();
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

export const uuidToHex = (uuid) => uuid.replace(/-/g, '').toLowerCase();
