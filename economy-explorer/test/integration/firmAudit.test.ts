import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import mysql from 'mysql2/promise';
import { sql } from 'kysely';

// Who is recorded when a firm's financials are read (ADT-274), against a real
// MariaDB. Owns its database (DB_NAME + '_firmaudit').
vi.hoisted(() => {
  process.env.DB_NAME = `${process.env.DB_NAME ?? 'economy_test'}_firmaudit`;
});
vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('@/lib/redis', () => ({ redis: () => null, tenantKey: (key: string) => key }));

import { HAS_DB, resetDb, testDbOptions, ALICE, BOB, CAROL } from './db';
import { permissionsFor } from '../role-fixtures';
import { db } from '@/lib/db';
import { getViewer, type Viewer } from '@/lib/auth/viewer';
import { loadFirm } from '@/app/firms/[firmName]/shared';
import { existsSync } from 'node:fs';
import { GET as exportStatements } from '@/app/firms/[firmName]/financials/export/route';

const d = HAS_DB ? describe : describe.skip;

const viewer = (uuidValue: string, ...roles: string[]): Viewer => ({
  anon: false, keycloakSub: `sub-${uuidValue}`, minecraftUuid: uuidValue, minecraftName: null, linked: true,
  role: roles[0] ?? 'player', capabilities: ['player', ...roles], permissions: permissionsFor('player', ...roles),
});

async function request(v: Viewer): Promise<Response> {
  vi.mocked(getViewer).mockResolvedValue(v);
  return exportStatements(new Request('http://localhost/firms/Acme%20Corp/financials/export'), { params: Promise.resolve({ firmName: 'Acme%20Corp' }) });
}
async function auditRows() {
  const r = await sql<{ action: string; path: string; target_type: string; target_id: string }>`
    SELECT action, path, target_type, target_id FROM explorer_audit ORDER BY at, target_id`.execute(db);
  return r.rows;
}

beforeAll(async () => {
  if (!HAS_DB) return;
  const { database, ...server } = testDbOptions();
  const conn = await mysql.createConnection(server);
  try { await conn.query(`CREATE DATABASE IF NOT EXISTS \`${database}\``); } finally { await conn.end(); }
  await resetDb();
}, 180_000);
beforeEach(async () => {
  if (HAS_DB) await sql`DELETE FROM explorer_audit`.execute(db);
});
afterAll(async () => {
  if (HAS_DB) await db.destroy();
});

// Acme Corp: Alice is the proprietor, Bob has finance access, Carol is a plain employee.
d('firm statements export', () => {
  it('records a staff reader who holds only the all-firms permission', async () => {
    const res = await request(viewer(CAROL, 'moderator'));
    expect(res.status).toBe(200);
    expect(await auditRows()).toEqual([
      { action: 'view', path: '/firms/Acme%20Corp/financials/export', target_type: 'firm', target_id: '1' },
    ]);
  });

  it('refuses a plain employee without finance access and records nothing', async () => {
    expect((await request(viewer(CAROL, 'player'))).status).toBe(403);
    expect(await auditRows()).toEqual([]);
  });

  it('serves the proprietor', async () => {
    expect((await request(viewer(ALICE, 'player'))).status).toBe(200);
  });

  it('records a finance employee as a relationship read of the firm accounts', async () => {
    expect((await request(viewer(BOB, 'player'))).status).toBe(200);
    expect(await auditRows()).toEqual([
      { action: 'relationship.read', path: '/firms/Acme%20Corp/financials/export', target_type: 'account', target_id: '3' },
    ]);
  });
});

d('firm Financials tab', () => {
  it('records a staff reader who is also a plain employee of the firm', async () => {
    vi.mocked(getViewer).mockResolvedValue(viewer(CAROL, 'moderator'));
    await loadFirm('Acme%20Corp', 'financials');
    expect(await auditRows()).toEqual([
      { action: 'view', path: '/firms/Acme%20Corp/financials', target_type: 'firm', target_id: '1' },
    ]);
  });

  it('does not record a plain employee who cannot see the tab', async () => {
    vi.mocked(getViewer).mockResolvedValue(viewer(CAROL, 'player'));
    expect((await loadFirm('Acme%20Corp', 'financials')).canSeeFinancials).toBe(false);
    expect(await auditRows()).toEqual([]);
  });
});

describe('per-account export route', () => {
  it('no longer exists', () => {
    expect(existsSync('app/accounts/[accountId]/export/route.ts')).toBe(false);
  });
});
