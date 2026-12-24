import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { RetireName } from '@/app/admin/names/retire-name';
import { retirePlayerNameAction } from '@/lib/actions/admin-names';
import { navigation, resetNavigation } from '../next-navigation';

vi.mock('next/navigation', () => import('../next-navigation'));
vi.mock('@/lib/actions/admin-names', () => ({ retirePlayerNameAction: vi.fn() }));

// The dialog of the Retire player name control on Admin → Names (PAR-501).

type Result = Awaited<ReturnType<typeof retirePlayerNameAction>>;

const KEY = 'government-player:203:00000000-0000-0000-0000-00000000a001';

function deferred<T>(): { promise: Promise<T>; resolve: (v: T) => void } {
  let resolve: (v: T) => void = () => {};
  const promise = new Promise<T>((r) => {
    resolve = r;
  });
  return { promise, resolve };
}

async function open() {
  const user = userEvent.setup();
  render(<RetireName rowKey={KEY} name="Sheriff" accountId={203} />);
  await user.click(screen.getByRole('button', { name: 'Retire player name Sheriff' }));
  const dialog = await screen.findByRole('dialog', { name: 'Retire the player name Sheriff' });
  return { user, dialog };
}

beforeEach(() => {
  resetNavigation();
  vi.mocked(retirePlayerNameAction).mockReset().mockResolvedValue({ ok: true });
});

describe('RetireName', () => {
  it('says what retiring does, in the words staff were promised', async () => {
    const { dialog } = await open();
    expect(dialog).toHaveAccessibleDescription("Sheriff is both a player and government account #203. The player's UUID already redirects to that account.");
    expect(dialog).toHaveTextContent("Retiring the name takes it away from the player, so only the government account holds it. The player's record, wallet and history are kept, and payments other plugins make to that UUID keep going to account #203.");
    expect(dialog).toHaveTextContent('Until the name namespace is enforced, that Minecraft account takes the name back if it joins the server again, and this row returns.');
    expect(retirePlayerNameAction).not.toHaveBeenCalled();
  });

  it('keeps Retire name disabled until the name is typed exactly', async () => {
    const { user, dialog } = await open();
    const retire = within(dialog).getByRole('button', { name: 'Retire name' });
    const input = within(dialog).getByRole('textbox', { name: 'Type Sheriff to confirm' });
    expect(retire).toBeDisabled();
    await user.type(input, 'sheriff');
    expect(retire).toBeDisabled();
    await user.clear(input);
    await user.type(input, 'Sheriff');
    expect(retire).toBeEnabled();
    await user.type(input, 'x');
    expect(retire).toBeDisabled();
  });

  it('sends only the row key and what was typed, then closes and refreshes the list', async () => {
    const { user, dialog } = await open();
    await user.type(within(dialog).getByRole('textbox', { name: 'Type Sheriff to confirm' }), 'Sheriff');
    await user.click(within(dialog).getByRole('button', { name: 'Retire name' }));

    expect(retirePlayerNameAction).toHaveBeenCalledExactlyOnceWith({ key: KEY, confirmation: 'Sheriff' });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(navigation.router.refresh).toHaveBeenCalledTimes(1);
  });

  it('shows a refusal inside the dialog and keeps it open without refreshing', async () => {
    vi.mocked(retirePlayerNameAction).mockResolvedValue({ ok: false, error: 'That player is now called Renamed. Refresh the page.' });
    const { user, dialog } = await open();
    await user.type(within(dialog).getByRole('textbox', { name: 'Type Sheriff to confirm' }), 'Sheriff');
    await user.click(within(dialog).getByRole('button', { name: 'Retire name' }));

    expect(await within(dialog).findByRole('alert')).toHaveTextContent('That player is now called Renamed. Refresh the page.');
    expect(screen.getByRole('dialog')).toBe(dialog);
    expect(navigation.router.refresh).not.toHaveBeenCalled();
    expect(within(dialog).getByRole('button', { name: 'Retire name' })).toBeEnabled();
  });

  it('clears an earlier refusal when it is tried again', async () => {
    vi.mocked(retirePlayerNameAction).mockResolvedValueOnce({ ok: false, error: 'Retype the name exactly.' });
    const { user, dialog } = await open();
    await user.type(within(dialog).getByRole('textbox', { name: 'Type Sheriff to confirm' }), 'Sheriff');
    await user.click(within(dialog).getByRole('button', { name: 'Retire name' }));
    await within(dialog).findByRole('alert');

    await user.click(within(dialog).getByRole('button', { name: 'Retire name' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(retirePlayerNameAction).toHaveBeenCalledTimes(2);
  });

  it('cannot be cancelled while the request runs', async () => {
    const pending = deferred<Result>();
    vi.mocked(retirePlayerNameAction).mockReturnValue(pending.promise);
    const { user, dialog } = await open();
    await user.type(within(dialog).getByRole('textbox', { name: 'Type Sheriff to confirm' }), 'Sheriff');
    await user.click(within(dialog).getByRole('button', { name: 'Retire name' }));

    expect(await within(dialog).findByRole('button', { name: 'Retiring…' })).toBeDisabled();
    expect(within(dialog).getByRole('button', { name: 'Cancel' })).toBeDisabled();
    pending.resolve({ ok: true });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });

  it('shows an audit warning instead of closing, and refreshes when it is dismissed', async () => {
    vi.mocked(retirePlayerNameAction).mockResolvedValue({ ok: true, warning: 'The name was retired but could not be recorded in the audit log: db down' });
    const { user, dialog } = await open();
    await user.type(within(dialog).getByRole('textbox', { name: 'Type Sheriff to confirm' }), 'Sheriff');
    await user.click(within(dialog).getByRole('button', { name: 'Retire name' }));

    expect(await within(dialog).findByRole('alert')).toHaveTextContent('The name was retired but could not be recorded in the audit log: db down');
    expect(within(dialog).queryByRole('button', { name: 'Retire name' })).toBeNull();
    expect(navigation.router.refresh).not.toHaveBeenCalled();

    await user.click(within(dialog).getByRole('button', { name: 'Close' }));
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(navigation.router.refresh).toHaveBeenCalledTimes(1);
  });

  it('starts empty each time it is opened', async () => {
    const { user, dialog } = await open();
    await user.type(within(dialog).getByRole('textbox', { name: 'Type Sheriff to confirm' }), 'Sheriff');
    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }));
    expect(screen.queryByRole('dialog')).toBeNull();

    await user.click(screen.getByRole('button', { name: 'Retire player name Sheriff' }));
    const again = await screen.findByRole('dialog', { name: 'Retire the player name Sheriff' });
    expect(within(again).getByRole('textbox', { name: 'Type Sheriff to confirm' })).toHaveValue('');
    expect(within(again).getByRole('button', { name: 'Retire name' })).toBeDisabled();
  });
});
