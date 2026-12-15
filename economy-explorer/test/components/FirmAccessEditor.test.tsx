import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { Editor } from '@/app/firms/[firmName]/access/Editor';
import { saveFirmRole } from '@/lib/actions/firmAccess';

vi.mock('next/navigation', () => ({ useRouter: () => ({ refresh: vi.fn() }) }));
vi.mock('@/lib/actions/firmAccess', () => ({ saveFirmRole: vi.fn(async () => null) }));

const data = {
  actions: ['chestshop.create', 'chestshop.stock', 'chestshop.destroy', 'money.spend', 'finance.read'].map(permission => ({
    permission, area: permission.split('.')[0]!, description: 'Description',
  })),
  roles: [
    { name: 'Owner', rank_order: 1, employees: null, grants: null },
    { name: 'Builder', rank_order: 2, employees: 'Alex', grants: 'money.spend' },
  ],
  canEdit: true, revision: 21, history: [],
};
const button = (name: string | RegExp) => screen.getByRole('button', { name });

it('edits only filtered nodes, retains other grants and sends the original revision', async () => {
  render(<Editor id={7} data={data} />);
  fireEvent.click(button(/Builder/));
  expect(screen.getByText('Via money.spend')).toBeTruthy();
  expect(button('Delete role')).toHaveProperty('disabled', true);
  fireEvent.change(screen.getByRole('searchbox'), { target: { value: 'chestshop.*' } });
  fireEvent.click(button('Grant 3 shown'));
  fireEvent.click(screen.getByRole('checkbox', { name: /chestshop.destroy/ }));
  fireEvent.click(button('Changed'));
  expect(screen.getAllByRole('checkbox')).toHaveLength(2);
  fireEvent.click(button('Save role'));
  await waitFor(() => expect(saveFirmRole).toHaveBeenCalledWith(7, {
    name: 'Builder', newName: 'Builder', operation: 'SAVE', rank: 2, revision: 21,
    actions: ['money.spend', 'chestshop.create', 'chestshop.stock'],
  }));
});

it('lets staff inspect effective access without editing it', () => {
  render(<Editor id={7} data={{ ...data, canEdit: false }} />);
  fireEvent.click(button(/Builder/));
  fireEvent.click(button('Granted'));
  expect(screen.getAllByRole('checkbox')).toHaveLength(2);
  expect(screen.getByRole('checkbox', { name: /finance.read/ })).toHaveProperty('disabled', true);
  expect(screen.queryByRole('button', { name: 'Save role' })).toBeNull();
});
