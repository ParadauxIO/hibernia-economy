import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Viewer } from '@/lib/auth/viewer';

const mocks = vi.hoisted(() => ({ canViewAccount: vi.fn(), findAccount: vi.fn() }));
vi.mock('@/lib/auth/access', () => ({ canViewAccount: mocks.canViewAccount, findAccount: mocks.findAccount }));
vi.mock('@/lib/services/account', () => ({ exportAccountBatch: vi.fn(), getAccountContext: vi.fn() }));

import { exportAccountId } from '@/lib/export/datasets/account-transactions';
import { getExport } from '@/lib/export/registry';

const viewer = { anon: false, keycloakSub: 'sub-alice' } as unknown as Extract<Viewer, { anon: false }>;
const stateWith = (...values: string[][]) => ({ filters: values.map((v) => ({ field: 'account', values: v })) }) as never;

beforeEach(() => vi.resetAllMocks());

describe('account history export authorisation', () => {
  const def = () => getExport('account-transactions')!;

  it.each([['-1'], ['0'], ['1.5'], ['01'], ['1e3'], [' 7'], ['7/../8'], ['12345678901'], ['']])(
    'refuses the account id %j without consulting the relationship check',
    async (id) => {
      expect(exportAccountId(stateWith([id]))).toBeNull();
      expect(await def().authorize(viewer, stateWith([id]))).toBe(false);
      expect(mocks.canViewAccount).not.toHaveBeenCalled();
    },
  );

  it('refuses a state that names no account or several', async () => {
    expect(await def().authorize(viewer, stateWith())).toBe(false);
    expect(await def().authorize(viewer, stateWith(['3', '4']))).toBe(false);
    expect(await def().authorize(viewer, stateWith(['3'], ['4']))).toBe(false);
    expect(mocks.canViewAccount).not.toHaveBeenCalled();
  });

  it('asks the page check about the one account named, and follows its answer', async () => {
    mocks.canViewAccount.mockResolvedValueOnce(true).mockResolvedValueOnce(false);
    expect(await def().authorize(viewer, stateWith(['3']))).toBe(true);
    expect(await def().authorize(viewer, stateWith(['3']))).toBe(false);
    expect(mocks.canViewAccount).toHaveBeenNthCalledWith(1, 3, viewer);
  });
});
