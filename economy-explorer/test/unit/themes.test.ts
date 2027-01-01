import { afterEach, describe, expect, it, vi } from 'vitest';
import { envTheme, parseTheme, THEMES } from '@/lib/themes';

afterEach(() => vi.unstubAllEnvs());

describe('themes', () => {
  it.each(THEMES)('accepts %s, whatever its case or padding', (theme) => {
    expect(parseTheme(` ${theme.toUpperCase()} `)).toBe(theme);
    vi.stubEnv('THEME', theme);
    expect(envTheme()).toBe(theme);
  });

  it('rejects anything else', () => {
    for (const value of ['green', '', 'clear', null, undefined]) expect(parseTheme(value)).toBeNull();
  });

  it('falls back to blue when THEME is unset or unknown', () => {
    vi.stubEnv('THEME', undefined);
    expect(envTheme()).toBe('blue');
    vi.stubEnv('THEME', 'green');
    expect(envTheme()).toBe('blue');
  });
});
