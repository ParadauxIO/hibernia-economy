// Next ships path-to-regexp (the matcher behind `headers()` sources) without types.
// @ts-expect-error TS7016: no declaration file for the vendored module
import { match } from 'next/dist/compiled/path-to-regexp';
import { describe, expect, it } from 'vitest';

import config from '../../next.config';

// Applies Next's header rules the way the router does: every rule whose source
// matches the path contributes its headers, later rules winning on conflicts.
async function headersFor(path: string): Promise<Record<string, string>> {
  const rules = await config.headers!();
  const out: Record<string, string> = {};
  for (const rule of rules) {
    if (match(rule.source, { decode: decodeURIComponent })(path)) {
      for (const h of rule.headers) out[h.key] = h.value;
    }
  }
  return out;
}

describe('security headers', () => {
  it.each(['/', '/accounts', '/docs', '/docs/x', '/_next/static/x.js', '/api/avatar/x'])(
    'sends transport and framing headers on %s',
    async (path) => {
      const h = await headersFor(path);
      expect(h['X-Content-Type-Options']).toBe('nosniff');
      expect(h['Referrer-Policy']).toBe('strict-origin-when-cross-origin');
      expect(h['Strict-Transport-Security']).toBe('max-age=31536000');
      expect(h['X-Frame-Options']).toBe('DENY');
      expect(h['Content-Security-Policy']).toBe("frame-ancestors 'none'");
    },
  );

  it('does not widen HSTS to subdomains or preload', async () => {
    const h = await headersFor('/');
    expect(h['Strict-Transport-Security']).not.toMatch(/includeSubDomains|preload/i);
  });

  it('keeps the existing cache behaviour', async () => {
    expect((await headersFor('/'))['Cache-Control']).toBe('no-store');
    expect((await headersFor('/docs/x'))['Cache-Control']).toBe('private, no-store');
    expect((await headersFor('/_next/static/x.js'))['Cache-Control']).toBeUndefined();
    expect((await headersFor('/api/avatar/x'))['Cache-Control']).toBeUndefined();
  });
});
