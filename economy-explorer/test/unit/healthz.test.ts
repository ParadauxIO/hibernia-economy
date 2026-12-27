import { describe, it, expect, vi, beforeEach } from 'vitest';

const rollupHealth = vi.fn();
vi.mock('@/lib/services/rollup', () => ({ rollupHealth }));
const getViewer = vi.fn();
vi.mock('@/lib/auth/viewer', () => ({ getViewer: () => getViewer() }));
const signedIn = (permissions: string[]) => ({ anon: false, linked: true, keycloakSub: 'ops', minecraftUuid: null, minecraftName: null, role: 'custom', capabilities: [], permissions });

import { GET } from '@/app/healthz/route';

describe('/healthz', () => {
  beforeEach(() => {
    rollupHealth.mockReset();
    getViewer.mockReset();
    getViewer.mockResolvedValue(signedIn(['feature_flags.read']));
  });

  it('stays a plain 200 "ok" that never touches the database', async () => {
    const res = await GET(new Request('http://explorer.test/healthz'));
    expect(res.status).toBe(200);
    expect(await res.text()).toBe('ok');
    expect(rollupHealth).not.toHaveBeenCalled();
  });

  it('?rollup=1 reports worker state and rollup health', async () => {
    rollupHealth.mockResolvedValue({ lastSuccessAt: '2026-10-26T04:00:00.000Z', stale: false, coverage: {} });
    const res = await GET(new Request('http://explorer.test/healthz?rollup=1'));
    expect(res.status).toBe(200);
    expect(await res.json()).toEqual({
      status: 'ok',
      // Off under Vitest by default (ROLLUP_WORKER unset).
      worker: { enabled: false, started: false, leader: false },
      rollup: { lastSuccessAt: '2026-10-26T04:00:00.000Z', stale: false, coverage: {} },
    });
  });

  it('?rollup=1 is still 200 when the database is unavailable, without leaking its error', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    rollupHealth.mockImplementation(async () => { throw new Error('connect ECONNREFUSED 10.0.0.5:3306'); });
    try {
      const res = await GET(new Request('http://explorer.test/healthz?rollup=1'));
      expect(res.status).toBe(200);
      const body = await res.json();
      expect(body.rollup).toEqual({ unavailable: true });
      expect(JSON.stringify(body)).not.toContain('10.0.0.5');
    } finally { warn.mockRestore(); }
  });

  it.each([
    ['an anonymous request', async () => ({ anon: true, permissions: [] })],
    ['a signed-in viewer without feature_flags.read', async () => signedIn(['firm.read'])],
    ['a request whose session cannot be read', async () => { throw new Error('no session'); }],
  ])('?rollup=1 gives %s only the liveness answer', async (_label, viewer) => {
    getViewer.mockImplementation(viewer);
    const res = await GET(new Request('http://explorer.test/healthz?rollup=1'));
    expect(res.status).toBe(200);
    expect(await res.text()).toBe('ok');
    expect(rollupHealth).not.toHaveBeenCalled();
  });

  it('answers ?rollup=1 for a permitted viewer even when the request carries forwarding headers', async () => {
    rollupHealth.mockResolvedValue({ stale: false });
    const res = await GET(new Request('http://explorer.test/healthz?rollup=1', { headers: { 'x-forwarded-for': '10.0.0.1', 'x-forwarded-host': 'explorer.example' } }));
    expect((await res.json()).rollup).toEqual({ stale: false });
  });

  it('never reads the session for the plain probe', async () => {
    await GET(new Request('http://explorer.test/healthz'));
    expect(getViewer).not.toHaveBeenCalled();
  });
});
