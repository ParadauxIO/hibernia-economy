import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/sql/me', () => ({}));
vi.mock('@/lib/sql/rollup', () => ({}));
vi.mock('@/lib/db', () => ({ db: {} }));

import { statementPath } from '@/lib/services/meStatements';
import { comparePayroll } from '@/lib/services/firm';

describe('statementPath', () => {
  const now = new Date('2026-12-25T12:00:00Z');
  it('keeps a valid month', () => expect(statementPath('2026-11', now)).toBe('/me/statements/2026-11'));
  it('drops a month that is malformed, in the future or before records began', () => {
    for (const raw of ['2026-13', 'abc', '2027-01', '2019-12', '2026-11/../../x', '']) {
      expect(statementPath(raw, now)).toBe('/me/statements');
    }
  });
});

describe('comparePayroll', () => {
  const row = (uuid: string, name: string | null, amount: bigint) => ({ uuid, name, amount });
  it('orders by amount, then name, then uuid, consistently in both argument orders', () => {
    const a = row('u1', 'Alma', 500n);
    const b = row('u2', 'Bram', 500n);
    const c = row('u3', 'Cara', 900n);
    expect(comparePayroll(a, b)).toBeLessThan(0);
    expect(comparePayroll(b, a)).toBeGreaterThan(0);
    expect(comparePayroll(a, a)).toBe(0);
    expect([a, b, c].sort(comparePayroll).map((r) => r.uuid)).toEqual(['u3', 'u1', 'u2']);
    expect([b, c, a].sort(comparePayroll).map((r) => r.uuid)).toEqual(['u3', 'u1', 'u2']);
  });
});
