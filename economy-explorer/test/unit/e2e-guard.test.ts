import { describe, expect, it } from 'vitest';
import { assertE2eShimIsSafe } from '@/lib/auth/e2eGuard';
import { loggableQuery } from '@/lib/accessLog';
import { MATTER_OPTIONS } from '@/lib/docs';
import matter from 'gray-matter';

describe('assertE2eShimIsSafe', () => {
  it('does nothing without the shim, whatever else is set', () => {
    expect(() => assertE2eShimIsSafe({ TREASURY_ADMIN_TOKEN: 't', DB_NAME: 'economy' })).not.toThrow();
  });
  it('allows the shim with test settings only', () => {
    expect(() => assertE2eShimIsSafe({ E2E_TEST_AUTH: '1', DB_NAME: 'explorer_test' })).not.toThrow();
    expect(() => assertE2eShimIsSafe({ E2E_TEST_AUTH: '1' })).not.toThrow();
  });
  it.each([
    [{ TREASURY_ADMIN_TOKEN: 'x' }, 'TREASURY_ADMIN_TOKEN'],
    [{ RECOVERY_KEYCLOAK_CLIENT_SECRET: 'x' }, 'RECOVERY_KEYCLOAK_CLIENT_SECRET'],
    [{ DB_NAME: 'economy' }, 'DB_NAME'],
  ])('refuses the shim next to %j', (env, name) => {
    expect(() => assertE2eShimIsSafe({ E2E_TEST_AUTH: '1', ...env })).toThrow(name);
  });
});

describe('access log query', () => {
  it('drops the query string for sign-in routes and keeps it elsewhere', () => {
    expect(loggableQuery('/api/auth/callback/keycloak', '?code=abc&state=def')).toBeUndefined();
    expect(loggableQuery('/accounts', '?page=1')).toBe('?page=1');
    expect(loggableQuery('/accounts', '')).toBeUndefined();
  });
});

describe('docs front matter', () => {
  it('reads YAML and refuses js front matter', () => {
    expect(matter('---\ntitle: A\n---\nbody', MATTER_OPTIONS).data).toEqual({ title: 'A' });
    expect(() => matter('---js\n({ title: 1 })\n---\nbody', MATTER_OPTIONS)).toThrow('js front matter disabled');
  });
});
