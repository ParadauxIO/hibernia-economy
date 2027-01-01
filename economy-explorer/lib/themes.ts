/**
 * The brand themes, one per server on the network. A theme is a colour set in
 * packages/design-system/styles/tokens.css plus the server's default identity
 * in lib/serverIdentity.ts. Safe to import from the proxy and client code.
 */
export const THEMES = ['blue', 'red', 'yellow'] as const;
export type Theme = (typeof THEMES)[number];

/** Reads a theme name from a cookie, query or env value; null when it isn't one. */
export function parseTheme(value: string | null | undefined): Theme | null {
  const name = value?.toLowerCase().trim();
  return THEMES.find((theme) => theme === name) ?? null;
}

/** The theme this deployment runs with (THEME). Blue when unset or unknown. */
export function envTheme(): Theme {
  return parseTheme(process.env.THEME) ?? 'blue';
}
