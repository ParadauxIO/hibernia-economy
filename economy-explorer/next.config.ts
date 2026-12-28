import type { NextConfig } from 'next';

const SECURITY_HEADERS = [
  { key: 'X-Content-Type-Options', value: 'nosniff' },
  { key: 'Referrer-Policy', value: 'strict-origin-when-cross-origin' },
  { key: 'Strict-Transport-Security', value: 'max-age=31536000' },
  { key: 'X-Frame-Options', value: 'DENY' },
  { key: 'Content-Security-Policy', value: "frame-ancestors 'none'" },
];

const config: NextConfig = {
  transpilePackages: ['@democracycraft/design-system'],
  // Multi-stage Docker build copies .next/standalone — trims node_modules to
  // only what server.js actually imports.
  output: 'standalone',

  // Bot mitigation: never let an intermediate cache hold rendered HTML, and
  // keep the app out of search. The /docs documentation site is the deliberate
  // exception — it's public and indexable. Build-hashed assets must also be
  // excluded: overriding their immutable cache headers forces every visit to
  // download the same JavaScript, CSS and fonts again. Player heads
  // (/api/avatar) are excluded too: they set a 24 h public cache themselves.
  async headers() {
    return [
      {
        // Transport and framing hardening for every response, including the
        // paths the entries below exclude (/docs, build assets, avatars). HSTS
        // deliberately omits includeSubDomains and preload.
        source: '/:path*',
        headers: SECURITY_HEADERS,
      },
      {
        // The customer approval page sends no address to other sites (it is
        // already unframeable, above). Not `no-referrer`: that would blank the
        // Origin header its server action is checked against.
        source: '/connect/:path*',
        headers: [{ key: 'Referrer-Policy', value: 'same-origin' }],
      },
      {
        // /api/avatar sets its own 24 h public cache (player heads hold no private data).
        source: '/((?!docs|_next/static|api/avatar/).*)',
        headers: [
          { key: 'Cache-Control', value: 'no-store' },
          { key: 'X-Robots-Tag', value: 'noindex, nofollow' },
        ],
      },
      {
        // Documentation stays public and indexable, but its shared layout can
        // contain a signed-in viewer's balance. Never share-cache that HTML.
        // Exclusion above also preserves its indexable page metadata.
        source: '/docs/:path*',
        headers: [
          { key: 'Cache-Control', value: 'private, no-store' },
          { key: 'X-Robots-Tag', value: 'index, follow' },
        ],
      },
      {
        source: '/docs',
        headers: [
          { key: 'Cache-Control', value: 'private, no-store' },
          { key: 'X-Robots-Tag', value: 'index, follow' },
        ],
      },
    ];
  },
  // Keep server function names: explorer_db_query_seconds{fn} labels each query
  // with the DAL function that ran it, read from the call stack (lib/metrics.ts).
  // Minified names would all collapse to one-letter labels. Client bundles are
  // still minified; this only affects the Node server output.
  experimental: { serverMinification: false },
  poweredByHeader: false,
  reactStrictMode: true,
  typedRoutes: true,
};

export default config;
