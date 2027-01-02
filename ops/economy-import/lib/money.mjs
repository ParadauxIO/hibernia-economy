// Money as whole cents in a BigInt. A balance never passes through a JavaScript
// number, so no amount is changed by floating point.

/** The largest amount a DECIMAL(19,2) ledger column holds. */
export const MAX_CENTS = 99_999_999_999_999_999_99n;

/**
 * Reads a decimal the way Essentials writes one (BigDecimal.toString, so "1E+3"
 * is possible). Fractions of a cent are dropped, towards zero: Treasury stores
 * two decimal places, and rounding up would create money.
 *
 * @returns {{ cents: bigint, exact: boolean } | null} null when the text is not a number
 */
export function parseAmount(text) {
  const match = /^([+-]?)(\d*)(?:\.(\d*))?(?:[eE]([+-]?\d{1,4}))?$/.exec(text.trim());
  if (!match) return null;
  const [, sign, whole, fraction = '', exponent = '0'] = match;
  if (!whole && !fraction) return null;
  const digits = BigInt(whole + fraction);
  const shift = Number(exponent) - fraction.length + 2;
  const divisor = shift < 0 ? 10n ** BigInt(-shift) : 1n;
  const size = shift < 0 ? digits / divisor : digits * 10n ** BigInt(shift);
  return { cents: sign === '-' ? -size : size, exact: digits % divisor === 0n };
}

/** "1234.50", the form the snapshot and the database use. */
export function toDecimal(cents) {
  const size = (cents < 0n ? -cents : cents).toString().padStart(3, '0');
  return `${cents < 0n ? '-' : ''}${size.slice(0, -2)}.${size.slice(-2)}`;
}

/** "1,234.50", for reading. No currency sign: each server has its own. */
export const show = (cents) => toDecimal(cents).replace(/\B(?=(\d{3})+\.)/g, ',');
