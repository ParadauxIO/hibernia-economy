import { beforeEach, describe, expect, it, vi } from 'vitest';
import { db } from '@/lib/db';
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

import { audit, AUDIT_NOTE, AuditWriteError, auditMutation } from '@/lib/audit';
import { actionError } from '@/lib/actionError';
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
  it('rolls an in-transaction change back by throwing when its audit row cannot be written', async () => {
    state.fail = true;
    await expect(auditMutation(viewer, change, db)).rejects.toBeInstanceOf(AuditWriteError);
  });

  it('shows the AuditWriteError message, not the generic failure text', async () => {
    state.fail = true;
    const error = await auditMutation(viewer, change, db).catch((e: unknown) => e);
    expect(actionError(error)).toBe(new AuditWriteError().message);
    expect(actionError(error)).not.toMatch(/Try again later/);
  });

  it('reports a change that is already committed as made, with a note, and logs the failure at error level', async () => {
    state.fail = true;
    const error = vi.spyOn(console, 'error').mockImplementation(() => {});
    expect(await auditMutation(viewer, change)).toBe(AUDIT_NOTE);
    expect(error).toHaveBeenCalledWith('[audit] insert failed:', expect.any(Error));
  });

  it('returns no note when the row is written', async () => {
    expect(await auditMutation(viewer, change)).toBeNull();
  });

  it('keeps a view fail-open', async () => {
    state.fail = true;
    await expect(audit({ viewer: viewer as never, method: 'GET', path: '/p', targetType: 'global', targetId: null, outcome: 200, sourceIp: null })).resolves.toBeUndefined();
  });
});

describe('audit source address', () => {
  const ipOf = () => state.params[0]!.find((p) => typeof p === 'string' && /^[0-9a-f.:]+$/i.test(p) && p.includes('.') && p !== '200');

  it('uses the gateway address', async () => {
    state.headers = new Headers({ 'x-envoy-external-address': '203.0.113.5', 'x-real-ip': '198.51.100.9' });
    await auditMutation(viewer, change);
    expect(ipOf()).toBe('203.0.113.5');
  });

  it('records no address without it, whatever other forwarding headers say', async () => {
    state.headers = new Headers({ 'x-real-ip': '198.51.100.9', 'x-forwarded-for': '192.0.2.77' });
    await auditMutation(viewer, change);
    expect(state.params[0]).not.toContain('198.51.100.9');
    expect(state.params[0]).toContain(null);
  });

  it('never reads X-Forwarded-For', async () => {
    state.headers = new Headers({ 'x-forwarded-for': '192.0.2.77, 10.0.0.1' });
    await auditMutation(viewer, change);
    expect(state.params[0]).not.toContain('192.0.2.77');
    expect(state.params[0]).toContain(null);
  });
});
