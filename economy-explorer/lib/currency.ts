/**
 * Per-tenant currency symbol. Read once at module-load from env so SSR can
 * format amounts without a per-request lookup. Falls back to "$" when unset.
 *
 * A plain symbol goes before the amount ("$", "£"). `{amount}` marks where the
 * amount goes instead: BusinessCraft's "{amount}kr" shows 1,234.50kr. Always
 * place it with `withCurrency` (lib/money), never by joining strings.
 */
export const CURRENCY_SYMBOL: string =
  process.env.CURRENCY_SYMBOL && process.env.CURRENCY_SYMBOL.trim().length > 0
    ? process.env.CURRENCY_SYMBOL.trim()
    : '$';
