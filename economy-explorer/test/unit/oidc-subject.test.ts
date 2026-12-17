import { describe, expect, it, vi } from 'vitest';
import type { NextAuthConfig } from 'next-auth';

const captured = vi.hoisted(() => ({ config: null as NextAuthConfig | null }));
vi.mock('next-auth', () => ({ default: (config: NextAuthConfig) => {
  captured.config = config;
  return { auth: vi.fn(), handlers: {}, signIn: vi.fn(), signOut: vi.fn() };
} }));
import '@/lib/auth/authjs';

describe('OIDC identity in the stateless session', () => {
  it('uses the verified provider subject instead of the generated Auth.js user ID and retains it on later requests', async () => {
    const jwt = captured.config!.callbacks!.jwt!;
    const token = await jwt({
      token: { sub: 'generated-local-user-id' }, user: { id: 'generated-local-user-id' },
      account: { type: 'oidc', provider: 'keycloak', providerAccountId: 'stable-keycloak-subject',
        access_token: 'must-not-be-retained', refresh_token: 'must-not-be-retained' },
      profile: { sub: 'stable-keycloak-subject', minecraft_uuid: 'player-uuid', minecraft_name: 'Player' },
    });
    expect(token).toEqual({ identityVersion: 1, sub: 'stable-keycloak-subject', minecraftUuid: 'player-uuid', minecraftName: 'Player' });
    expect(await jwt({ token: token!, user: { id: 'ignored' }, account: null })).toEqual(token);
  });
});

it('rejects pre-migration sessions even when they have a Minecraft claim', async () => {
  const jwt = captured.config!.callbacks!.jwt!;
  expect(await jwt({ token: { sub: 'legacy', minecraftUuid: 'uuid' }, user: { id: 'legacy' }, account: null })).toBeNull();
});

it('keeps the same subject across devices and reauthentication after expiry', async () => {
  const jwt = captured.config!.callbacks!.jwt!;
  for (const id of ['desktop', 'mobile', 'new-login']) {
    expect(await jwt({ token: { sub: id }, user: { id },
      account: { type: 'oidc', provider: 'keycloak', providerAccountId: 'stable' },
      profile: { sub: 'stable' },
    })).toMatchObject({ sub: 'stable', identityVersion: 1 });
  }
});
