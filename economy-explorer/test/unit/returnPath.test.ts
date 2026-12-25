import { describe, expect, it } from 'vitest';
import { MAX_RETURN_PATH_LENGTH, safeReturnPath } from '@/lib/auth/returnPath';

describe('safeReturnPath', () => {
  it('keeps same-site paths with a query', () => {
    expect(safeReturnPath('/accounts?page=2')).toBe('/accounts?page=2');
  });

  it.each([undefined, 42, ['/a'], '', 'accounts', '//evil.example', 'https://evil.example', '/a\\b', '/a\nb', '/a\u0000b', '/a\u007fb'])(
    'falls back to / for %j', (value) => {
      expect(safeReturnPath(value)).toBe('/');
    });

  it('caps the length', () => {
    expect(safeReturnPath('/' + 'a'.repeat(MAX_RETURN_PATH_LENGTH - 2))).toHaveLength(MAX_RETURN_PATH_LENGTH - 1);
    expect(safeReturnPath('/' + 'a'.repeat(MAX_RETURN_PATH_LENGTH))).toBe('/');
  });
});
