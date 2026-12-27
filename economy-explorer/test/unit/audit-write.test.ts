import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Kysely } from 'kysely';

const state = vi.hoisted(() => ({ fail: false, params: [] as unknown[][], headers: new Headers() }));

vi.mock('next/headers', () => ({ headers: async () => state.headers }));
vi.mock('@/lib/db', async () => {
  const { DummyDriver, Kysely, MysqlAdapter, MysqlIntrospector, MysqlQueryCompiler } = await import('kysely');
  class RecordingDriver extends DummyDriver {
    override async acquireConnection() {
      return {
        executeQuery: async (query: { parameters: readonly unknown[] }) => {
          if (state.fail) throw new Error('insert refused');
          state.params.push([...query.parameters]);
          return { rows: [] };
        },
        streamQuery: async function* () { /* unused */ },
      };
    }
  }
  return {
    db: new Kysely({
      dialect: {
        createAdapter: () => new MysqlAdapter(),
        createDriver: () => new RecordingDriver(),
        createIntrospector: (k: Kysely<unknown>) => new MysqlIntrospector(k),
        createQueryCompiler: () => new MysqlQueryCompiler(),
      },
    }),
    uuidToBin: (u: string) => u,
  };
});
vi.mock('@/lib/redis', () => ({ redis: () => null, tenantKey: (k: string) => k }));

import { audit, AuditWriteError, auditMutation } from '@/lib/audit';
import type { Viewer } from '@/lib/auth/viewer';


const viewer = {
  anon: false, linked: true, keycloakSub: 'sub-1', minecraftUuid: '11111111-1111-1111-1111-111111111111', minecraftName: 'Alice', permissions: [],
} as unknown as Viewer;

const change = { action: 'group.create', path: '/admin/groups/create', targetType: 'group', targetId: 1, before: null, after: { name: 'G' } } as const;

beforeEach(() => {
  state.fail = false;
  state.params = [];
  state.headers = new Headers();
  vi.spyOn(console, 'warn').mockImplementation(() => {});
});

describe('audit write failures', () => {
  it('fails an admin change when its audit row cannot be written', async () => {
    state.fail = true;
    await expect(auditMutation(viewer, change)).rejects.toBeInstanceOf(AuditWriteError);
  });

  it('keeps a view fail-open', async () => {
    state.fail = true;
    await expect(audit({ viewer: viewer as never, method: 'GET', path: '/p', targetType: 'global', targetId: null, outcome: 200, sourceIp: null })).resolves.toBeUndefined();
  });
});

describe('audit source address', () => {
  const ipOf = () => state.params[0]!.find((p) => typeof p === 'string' && /^[0-9a-f.:]+$/i.test(p) && p.includes('.') && p !== '200');

  it('uses the gateway address first, then the ingress address', async () => {
    state.headers = new Headers({ 'x-envoy-external-address': '203.0.113.5', 'x-real-ip': '198.51.100.9' });
    await auditMutation(viewer, change);
    expect(ipOf()).toBe('203.0.113.5');
    state.params = [];
    state.headers = new Headers({ 'x-real-ip': '198.51.100.9' });
    await auditMutation(viewer, change);
    expect(ipOf()).toBe('198.51.100.9');
  });

  it('never reads X-Forwarded-For', async () => {
    state.headers = new Headers({ 'x-forwarded-for': '192.0.2.77, 10.0.0.1' });
    await auditMutation(viewer, change);
    expect(state.params[0]).not.toContain('192.0.2.77');
    expect(state.params[0]).toContain(null);
  });
});
