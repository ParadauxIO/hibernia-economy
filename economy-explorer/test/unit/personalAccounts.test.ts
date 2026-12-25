import { describe, expect, it } from 'vitest';
import { personalOf, type MyAccount } from '@/lib/services/meGroups';

const ME = '00000000-0000-0000-0000-000000000001';
const OTHER = '00000000-0000-0000-0000-000000000002';

const account = (o: Partial<MyAccount> & { id: number }): MyAccount => ({
  type: 'PERSONAL', name: `acct ${o.id}`, ownerUuid: ME, ownerName: 'Me', archived: false, createdAt: new Date(0),
  balance: '0.00', firmId: null, firmName: null, relations: [{ kind: 'owner', detail: null }], ...o,
});

describe('personalOf', () => {
  it('sums only the player\'s own personal accounts', () => {
    const result = personalOf([
      account({ id: 1, balance: '100.25' }),
      account({ id: 2, balance: '50.00' }),
    ], ME);
    expect(result.ids).toEqual([1, 2]);
    expect(result.balance).toBe(15025n);
  });

  it('never includes a firm or government balance', () => {
    const result = personalOf([
      account({ id: 1, balance: '10.00' }),
      account({ id: 2, type: 'BUSINESS', ownerUuid: null, firmId: 7, balance: '9000.00', relations: [{ kind: 'firm_finance', detail: 'Treasurer' }] }),
      account({ id: 3, type: 'BUSINESS', balance: '500.00' }),
      account({ id: 4, type: 'GOVERNMENT', balance: '123456.00', relations: [{ kind: 'group', detail: 'staff' }] }),
    ], ME);
    expect(result.ids).toEqual([1]);
    expect(result.balance).toBe(1000n);
  });

  it('leaves out personal accounts the player only shares or was given view access to', () => {
    const result = personalOf([
      account({ id: 1, balance: '5.00' }),
      account({ id: 2, ownerUuid: OTHER, balance: '70.00', relations: [{ kind: 'member', detail: null }] }),
      account({ id: 3, balance: '80.00', relations: [{ kind: 'viewer', detail: null }] }),
    ], ME);
    expect(result.accounts.map((a) => a.id)).toEqual([1]);
    expect(result.balance).toBe(500n);
  });

  it('is empty and zero without personal accounts', () => {
    expect(personalOf([], ME)).toEqual({ accounts: [], ids: [], balance: 0n });
  });
});
