import 'server-only';
import { cookies } from 'next/headers';
import { envTheme, parseTheme, type Theme } from '@/lib/themes';

/**
 * Resolve the active brand theme: ?theme= cookie override (set by the proxy)
 * then the THEME env default. Shared by the layout and any page that needs
 * server-identity (e.g. the map link on the shops pages).
 */
export async function resolveTheme(): Promise<Theme> {
  const c = await cookies();
  return parseTheme(c.get('theme')?.value) ?? envTheme();
}

/** The user's surface-mode *choice*. 'system' follows the OS preference and is
 * resolved client-side (see the no-FOUC script in the layout); the server can't
 * know the OS preference, so SSR falls back to dark for it. Default: dark
 * (unchanged for cookie-less visitors — 'system' is opt-in via the toggle). */
export type ModeChoice = 'system' | 'dark' | 'light';
