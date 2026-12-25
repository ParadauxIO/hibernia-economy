import NextAuth from 'next-auth';
import Keycloak from 'next-auth/providers/keycloak';
import { withoutUndefined } from '@/lib/util/withoutUndefined';

/**
 * Auth.js v5 + Keycloak.
 *
 * Notes for the `treasury-explorer` realm/client:
 * - Public client (PKCE), no secret. We still set `clientSecret: ''` because the
 *   provider field is required; `client.token_endpoint_auth_method = 'none'`
 *   forces the public-client flow on the wire.
 * - The `minecraft_uuid` / `minecraft_name` user attributes are exposed on the ID
 *   token via a protocol mapper; we lift them onto the stateless session JWT.
 * - We deliberately DO NOT store the Keycloak access/refresh tokens in the session.
 *   Normal explorer requests read the economy DB directly. Password recovery uses
 *   separate server-side service credentials, never user tokens. Previously,
 *   stashing two full JWTs bloated the session cookie past the ~4 KB browser limit,
 *   so Auth.js chunked it — and mobile browsers / Safari (ITP, stricter cookie caps)
 *   drop or truncate the chunks. That left users effectively logged out on some
 *   devices and unable to see their own data while it worked on others. Keeping the
 *   cookie tiny (sub + minecraft claim only) makes the session reliable everywhere;
 *   session lifetime is governed by Auth.js's own JWT maxAge.
 */
export const { auth, handlers, signIn, signOut } = NextAuth({
  providers: [
    Keycloak({
      ...withoutUndefined({ issuer: process.env.AUTH_KEYCLOAK_ISSUER, clientId: process.env.AUTH_KEYCLOAK_ID }),
      clientSecret: process.env.AUTH_KEYCLOAK_SECRET ?? '',
      client: { token_endpoint_auth_method: 'none' },
    }),
  ],
  session: { strategy: 'jwt' },
  callbacks: {
    async jwt({ token, account, profile }) {
      // First sign-in carries the ID-token profile: lift the minecraft claim onto
      // the session JWT. On later requests account/profile are absent and the value
      // already on the token is preserved.
      if (account) {
        if (account.provider !== 'keycloak' || !profile?.sub || profile.sub !== account.providerAccountId) return null;
        token.identityVersion = 1;
        // Auth.js creates a local user ID even without an adapter. Its default
        // token.sub is therefore not the stable OIDC subject used by our identity
        // links. providerAccountId comes from the verified provider response.
        token.sub = account.providerAccountId;
        const p = profile as { minecraft_uuid?: unknown; minecraft_name?: unknown; preferred_username?: unknown };
        if (typeof p.preferred_username === 'string') token.username = p.preferred_username;
        if (typeof p.minecraft_uuid === 'string') token.minecraftUuid = p.minecraft_uuid;
        if (typeof p.minecraft_name === 'string') token.minecraftName = p.minecraft_name;
      }
      // A refresh cannot prove the origin of a pre-migration subject. Force OIDC sign-in.
      return token.identityVersion === 1 && token.sub ? token : null;
    },
    async session({ session, token }) {
      session.keycloakSub = typeof token.sub === 'string' ? token.sub : undefined;
      session.minecraftUuid = typeof token.minecraftUuid === 'string' ? token.minecraftUuid : undefined;
      session.username = typeof token.username === 'string' ? token.username : undefined;
      session.minecraftName = typeof token.minecraftName === 'string' ? token.minecraftName : undefined;
      return session;
    },
  },
});
