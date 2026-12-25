import { beforeEach, describe, expect, it, vi } from 'vitest';

const mocks = vi.hoisted(() => ({ execute: vi.fn(), statements: [] as string[] }));
vi.mock('server-only', () => ({}));
vi.mock('@/lib/db', () => ({ db: {} }));
vi.mock('kysely', () => ({
  sql: (strings: TemplateStringsArray) => {
    const text = strings.join('?').replace(/\s+/g, ' ').trim();
    return { execute: async () => { mocks.statements.push(text); return mocks.execute(text); } };
  },
}));
import { insertLinkCode, deleteLinkCodesForSub } from '@/lib/sql/link';

const args = { code: 'ABCDEFGH', sub: 'sub-1', minecraftName: null, webUsername: 'webuser', ttlSeconds: 300 };

beforeEach(() => { mocks.execute.mockReset(); mocks.statements.length = 0; });

describe('insertLinkCode', () => {
  it('stores the web username when the column exists', async () => {
    await insertLinkCode(args);
    expect(mocks.statements).toHaveLength(1);
    expect(mocks.statements[0]).toContain('web_username');
  });

  it.each([{ errno: 1054 }, { code: 'ER_BAD_FIELD_ERROR' }, { cause: { errno: 1054 } }])(
    'falls back to the original insert when the column is missing (%o)',
    async (failure) => {
      mocks.execute.mockImplementationOnce(() => { throw Object.assign(new Error('Unknown column'), failure); });
      await insertLinkCode(args);
      expect(mocks.statements).toHaveLength(2);
      expect(mocks.statements[0]).toContain('web_username');
      expect(mocks.statements[1]).not.toContain('web_username');
      expect(mocks.statements[1]).toContain('INSERT INTO explorer_link_code');
    },
  );

  it('does not hide other database errors', async () => {
    mocks.execute.mockImplementationOnce(() => { throw Object.assign(new Error('duplicate'), { errno: 1062 }); });
    await expect(insertLinkCode(args)).rejects.toThrow('duplicate');
    expect(mocks.statements).toHaveLength(1);
  });
});

describe('deleteLinkCodesForSub', () => {
  it('deletes by login subject', async () => {
    await deleteLinkCodesForSub('sub-1');
    expect(mocks.statements[0]).toContain('DELETE FROM explorer_link_code WHERE keycloak_sub');
  });
});
