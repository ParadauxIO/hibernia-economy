import { describe, expect, it } from 'vitest';

import { buildCspReportOnly, generateNonce, originOf } from '../../lib/csp';

const prod = { NODE_ENV: 'production' };

function directive(policy: string, name: string): string[] {
  const found = policy.split('; ').find((d) => d.startsWith(`${name} `));
  return found ? found.split(' ').slice(1) : [];
}

describe('content security policy', () => {
  it('puts the request nonce on scripts and styles', () => {
    const policy = buildCspReportOnly({ nonce: 'abc123', env: prod });
    expect(directive(policy, 'script-src')).toContain("'nonce-abc123'");
    expect(directive(policy, 'style-src')).toContain("'nonce-abc123'");
  });

  it('forbids framing, plugins and unsafe script sources', () => {
    const policy = buildCspReportOnly({ nonce: 'n', env: prod });
    expect(directive(policy, 'frame-ancestors')).toEqual(["'none'"]);
    expect(directive(policy, 'object-src')).toEqual(["'none'"]);
    expect(directive(policy, 'base-uri')).toEqual(["'self'"]);
    expect(directive(policy, 'script-src')).not.toContain("'unsafe-inline'");
    expect(directive(policy, 'script-src')).not.toContain("'unsafe-eval'");
    expect(directive(policy, 'style-src')).not.toContain("'unsafe-inline'");
  });

  it('allows the analytics and icon origins only when configured', () => {
    const bare = buildCspReportOnly({ nonce: 'n', env: prod });
    expect(bare).not.toContain('umami');
    expect(directive(bare, 'img-src')).toContain('https://static.minecraftitemids.com');

    const policy = buildCspReportOnly({
      nonce: 'n',
      env: {
        ...prod,
        UMAMI_SCRIPT_URL: 'https://umami.example.net/script.js',
        FARO_COLLECTOR_URL: 'https://faro.example.net/collect',
        ITEM_ICON_BASE: 'https://icons.example.net/sprites/',
      },
    });
    expect(directive(policy, 'script-src')).toContain('https://umami.example.net');
    expect(directive(policy, 'connect-src')).toEqual(expect.arrayContaining(["'self'", 'https://umami.example.net', 'https://faro.example.net']));
    expect(directive(policy, 'img-src')).toContain('https://icons.example.net');
  });

  it('ignores unusable configured URLs', () => {
    expect(originOf('')).toBeNull();
    expect(originOf('not a url')).toBeNull();
    expect(originOf('javascript:alert(1)')).toBeNull();
    expect(originOf(' https://a.example.net/x?y=1 ')).toBe('https://a.example.net');
  });

  it('generates a different base64 nonce each time', () => {
    const a = generateNonce();
    expect(a).toMatch(/^[A-Za-z0-9+/]{22}==$/);
    expect(generateNonce()).not.toBe(a);
  });
});
