import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent, { type UserEvent } from '@testing-library/user-event';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { RemoveRedirectButton, SaveRedirectButton } from '@/app/admin/account-redirects/RedirectForms';
import { removeAccountRedirectAction, reviewAccountRedirectAction, saveAccountRedirectAction } from '@/lib/actions/accountRedirects';
import type { RedirectReview } from '@/lib/services/accountRedirects';
import { navigation, resetNavigation } from '../next-navigation';

vi.mock('next/navigation', () => import('../next-navigation'));
vi.mock('@/lib/actions/accountRedirects', () => ({
  reviewAccountRedirectAction: vi.fn(),
  saveAccountRedirectAction: vi.fn(),
  removeAccountRedirectAction: vi.fn(),
}));

// The dialogs stay mounted while closed. A closed <dialog> is not rendered, so
// role queries only ever see the one that is open.

type ReviewResult = Awaited<ReturnType<typeof reviewAccountRedirectAction>>;
type SaveResult = Awaited<ReturnType<typeof saveAccountRedirectAction>>;

const INTERIOR = { uuid: '11111111-1111-4111-8111-111111111111', name: 'GovInterior' };
const OREGON = { uuid: 'a3521f89-b5d0-4860-a0a0-5467f82e3233', name: 'DCGovernmentOR' };
const NAMELESS = { uuid: '33333333-3333-4333-8333-333333333333', name: null };
const TARGETS = [
  { accountId: 201, label: 'GovInterior (#201)' },
  { accountId: 202, label: 'DCGovernmentOR (#202)' },
];
const STORED = { accountId: 201, accountLabel: 'GovInterior (#201)', note: 'Legacy ledger' };

/** What the server resolves for GovInterior → #201, unless a test says otherwise. */
function review(overrides: Partial<RedirectReview> = {}): RedirectReview {
  return {
    player: { uuid: INTERIOR.uuid, name: 'GovInterior', known: true, lastSeen: '2024-02-18T10:00:00.000Z' },
    current: null,
    target: { accountId: 201, name: 'GovInterior' },
    wallet: { accountId: 211, balance: '$84.46' },
    ...overrides,
  };
}

/** Chrome moves focus to the page when the pressed button is disabled for its request. jsdom leaves it on the button. */
function dropFocusAsChromeDoes(): void {
  (document.activeElement as HTMLElement).blur();
  expect(document.body).toHaveFocus();
}

/**
 * What has focus at the moment a refusal appears in the dialog, not a moment
 * later: a keyboard user must never find the refusal on screen with focus still
 * on the page.
 */
async function focusWhenRefused(dialog: HTMLElement, refuse: () => void): Promise<Element | null> {
  let focused: Element | null | undefined;
  const observer = new MutationObserver(() => {
    if (focused === undefined && within(dialog).queryByRole('alert')) focused = document.activeElement;
  });
  observer.observe(dialog, { childList: true, subtree: true });
  refuse();
  await within(dialog).findByRole('alert');
  observer.disconnect();
  if (focused === undefined) throw new Error('The refusal appeared without the dialog changing.');
  return focused;
}

/** A promise the test resolves by hand, to observe the pending state. */
function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void } {
  let resolve: (value: T) => void = () => {};
  const promise = new Promise<T>((r) => { resolve = r; });
  return { promise, resolve };
}

const button = (within_: HTMLElement, name: string) => within(within_).getByRole('button', { name });
const who = (dialog: HTMLElement) => within(dialog).getByRole('textbox', { name: 'Player name or UUID' });
const account = (dialog: HTMLElement) => within(dialog).getByRole('combobox', { name: 'Government account' });
const note = (dialog: HTMLElement) => within(dialog).getByRole('textbox', { name: 'Note' });
const choices = (dialog: HTMLElement) => within(account(dialog)).getAllByRole('option').map((option) => option.textContent);

/** The value beside a label in the review. */
function fact(dialog: HTMLElement, label: string): HTMLElement {
  const value = within(dialog).getByText(label, { selector: 'dt' }).nextElementSibling;
  if (!(value instanceof HTMLElement)) throw new Error(`"${label}" has no value`);
  return value;
}

async function open(trigger: string, title = trigger): Promise<{ user: UserEvent; dialog: HTMLElement }> {
  const user = userEvent.setup();
  await user.click(screen.getByRole('button', { name: trigger }));
  return { user, dialog: screen.getByRole('dialog', { name: title }) };
}

/** Opens "New redirect" and fills it in for GovInterior → #201. */
async function fillNew(noteText = ''): Promise<{ user: UserEvent; dialog: HTMLElement }> {
  render(<SaveRedirectButton targets={TARGETS} />);
  const { user, dialog } = await open('New redirect');
  await user.type(who(dialog), 'govinterior');
  await user.selectOptions(account(dialog), '201');
  if (noteText) await user.type(note(dialog), noteText);
  return { user, dialog };
}

beforeEach(() => {
  resetNavigation('/admin/account-redirects');
  vi.mocked(reviewAccountRedirectAction).mockReset().mockResolvedValue({ ok: true, review: review() });
  vi.mocked(saveAccountRedirectAction).mockReset().mockResolvedValue({ ok: true });
  vi.mocked(removeAccountRedirectAction).mockReset().mockResolvedValue({ ok: true });
});

describe('SaveRedirectButton: a new redirect', () => {
  it('is closed until opened, then asks for a player, a government account and a note', async () => {
    render(<SaveRedirectButton targets={TARGETS} />);
    expect(screen.queryByRole('dialog')).toBeNull();
    const { dialog } = await open('New redirect');
    expect(dialog).toHaveAccessibleDescription('A redirect sends a Minecraft account’s Vault payments to a government account instead of its personal wallet.');
    expect(who(dialog)).toHaveValue('');
    expect(who(dialog)).toHaveAccessibleDescription('The Minecraft account that plugins pay through Vault. Use the UUID when no name is on record.');
    expect(account(dialog)).toHaveValue('');
    expect(choices(dialog)).toEqual(['Choose an account', 'GovInterior (#201)', 'DCGovernmentOR (#202)']);
    expect(note(dialog)).toHaveValue('');
    expect(note(dialog)).toHaveAccessibleDescription('Why this redirect exists, for whoever reads it later.');
  });

  it('has nothing to review until a player and an account are given', async () => {
    render(<SaveRedirectButton targets={TARGETS} />);
    const { user, dialog } = await open('New redirect');
    expect(button(dialog, 'Review')).toBeDisabled();
    await user.selectOptions(account(dialog), '201');
    await user.type(who(dialog), '   ');
    expect(button(dialog, 'Review')).toBeDisabled();
    await user.type(who(dialog), 'GovInterior');
    expect(button(dialog, 'Review')).toBeEnabled();
    await user.selectOptions(account(dialog), '');
    expect(button(dialog, 'Review')).toBeDisabled();
    expect(reviewAccountRedirectAction).not.toHaveBeenCalled();
  });

  it('reviews what was typed, then creates the redirect the server resolved', async () => {
    const { user, dialog } = await fillNew('  Legacy EssentialsX ledger  ');
    await user.click(button(dialog, 'Review'));
    expect(reviewAccountRedirectAction).toHaveBeenCalledExactlyOnceWith({ player: 'govinterior', accountId: 201, expectedAccountId: null });

    expect(await within(dialog).findByText('Will pay into')).toBeInTheDocument();
    expect(dialog).toHaveAccessibleDescription('Check the account and what changes, then confirm.');
    expect(fact(dialog, 'Minecraft account')).toHaveTextContent(`GovInterior${INTERIOR.uuid}`);
    expect(fact(dialog, 'Last seen').querySelector('time')).toHaveAttribute('datetime', '2024-02-18T10:00:00.000Z');
    expect(fact(dialog, 'Will pay into')).toHaveTextContent('GovInterior (#201)');
    // The note as it will be stored, not as it was typed.
    expect(fact(dialog, 'Note').textContent).toBe('Legacy EssentialsX ledger');
    expect(within(dialog).queryByText('Pays into now')).toBeNull();
    expect(within(dialog).queryByText('Never seen')).toBeNull();
    expect(dialog).toHaveTextContent('Whoever controls this Minecraft account will be able to spend from GovInterior (#201) through any plugin that pays with Vault, such as shops and pay commands.');
    expect(dialog).toHaveTextContent('Vault stops using their personal wallet #211, which holds $84.46. The money stays there until someone moves it.');
    expect(dialog).toHaveTextContent('Game servers apply the change within about 30 seconds.');
    expect(saveAccountRedirectAction).not.toHaveBeenCalled();

    await user.click(button(dialog, 'Create redirect'));
    // The UUID the server resolved from the name, not the text that was typed.
    expect(saveAccountRedirectAction).toHaveBeenCalledExactlyOnceWith({ playerUuid: INTERIOR.uuid, accountId: 201, note: 'Legacy EssentialsX ledger', expectedAccountId: null });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(navigation.router.refresh).toHaveBeenCalledTimes(1);
  });

  it('saves no note when none was typed', async () => {
    const { user, dialog } = await fillNew();
    await user.click(button(dialog, 'Review'));
    await within(dialog).findByText('Will pay into');
    expect(fact(dialog, 'Note')).toHaveTextContent('None');
    await user.click(button(dialog, 'Create redirect'));
    expect(saveAccountRedirectAction).toHaveBeenCalledExactlyOnceWith({ playerUuid: INTERIOR.uuid, accountId: 201, note: null, expectedAccountId: null });
  });

  it('names the wallet without a balance when the viewer may not read it', async () => {
    vi.mocked(reviewAccountRedirectAction).mockResolvedValue({ ok: true, review: review({ wallet: { accountId: 211, balance: null } }) });
    const { user, dialog } = await fillNew();
    await user.click(button(dialog, 'Review'));
    await within(dialog).findByText('Will pay into');
    expect(dialog).toHaveTextContent('Vault stops using their personal wallet #211. The money stays there until someone moves it.');
    expect(dialog).not.toHaveTextContent('which holds');
  });

  it('warns about a UUID that has never been seen, and has no wallet or last visit to show', async () => {
    vi.mocked(reviewAccountRedirectAction).mockResolvedValue({
      ok: true,
      review: review({ player: { uuid: NAMELESS.uuid, name: null, known: false, lastSeen: null }, target: { accountId: 204, name: null }, wallet: null }),
    });
    const { user, dialog } = await fillNew();
    await user.click(button(dialog, 'Review'));
    expect(await within(dialog).findByText('Never seen')).toBeInTheDocument();
    expect(dialog).toHaveTextContent('No player with this UUID has joined this economy. Check it is the UUID the plugin pays before you save.');
    expect(fact(dialog, 'Minecraft account')).toHaveTextContent(`No name on record${NAMELESS.uuid}`);
    expect(fact(dialog, 'Will pay into')).toHaveTextContent('Unnamed account (#204)');
    expect(within(dialog).queryByText('Last seen')).toBeNull();
    expect(dialog).not.toHaveTextContent('personal wallet');
    await user.click(button(dialog, 'Create redirect'));
    expect(saveAccountRedirectAction).toHaveBeenCalledExactlyOnceWith({ playerUuid: NAMELESS.uuid, accountId: 204, note: null, expectedAccountId: null });
  });

  it('stays on the form with the reason when the review is refused, and drops the reason on the next try', async () => {
    vi.mocked(reviewAccountRedirectAction).mockResolvedValue({ ok: false, error: 'No player named “govinterior” has been seen on this economy. Enter their UUID instead.' });
    const { user, dialog } = await fillNew();
    await user.click(button(dialog, 'Review'));
    const alert = await within(dialog).findByRole('alert');
    expect(alert).toHaveTextContent('No player named “govinterior” has been seen on this economy. Enter their UUID instead.');
    expect(alert).toHaveClass('state-error');
    expect(who(dialog)).toHaveValue('govinterior');
    expect(within(dialog).queryByText('Will pay into')).toBeNull();

    const retry = deferred<ReviewResult>();
    vi.mocked(reviewAccountRedirectAction).mockReturnValue(retry.promise);
    await user.click(button(dialog, 'Review'));
    expect(within(dialog).queryByRole('alert')).toBeNull();
    retry.resolve({ ok: true, review: review() });
    await within(dialog).findByText('Will pay into');
    expect(within(dialog).queryByRole('alert')).toBeNull();
    expect(saveAccountRedirectAction).not.toHaveBeenCalled();
  });

  it('stays on the review with the reason when saving is refused, and Back returns to the form as it was', async () => {
    vi.mocked(saveAccountRedirectAction).mockResolvedValue({ ok: false, error: 'That player already has a redirect to account #204.' });
    const { user, dialog } = await fillNew('why');
    await user.click(button(dialog, 'Review'));
    await user.click(await within(dialog).findByRole('button', { name: 'Create redirect' }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('That player already has a redirect to account #204.');
    expect(within(dialog).getByText('Will pay into')).toBeInTheDocument();
    expect(button(dialog, 'Create redirect')).toBeEnabled();
    expect(navigation.router.refresh).not.toHaveBeenCalled();

    // A retry does not keep showing the refusal it is retrying.
    const retry = deferred<SaveResult>();
    vi.mocked(saveAccountRedirectAction).mockReturnValue(retry.promise);
    await user.click(button(dialog, 'Create redirect'));
    expect(within(dialog).queryByRole('alert')).toBeNull();
    retry.resolve({ ok: false, error: 'Treasury is unavailable.' });
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('Treasury is unavailable.');

    await user.click(button(dialog, 'Back'));
    expect(within(dialog).queryByRole('alert')).toBeNull();
    expect(who(dialog)).toHaveValue('govinterior');
    expect(account(dialog)).toHaveValue('201');
    expect(note(dialog)).toHaveValue('why');
  });

  it('cannot be dismissed while it is checking or saving', async () => {
    const checking = deferred<ReviewResult>();
    vi.mocked(reviewAccountRedirectAction).mockReturnValue(checking.promise);
    const { user, dialog } = await fillNew();
    await user.click(button(dialog, 'Review'));
    expect(button(dialog, 'Checking…')).toBeDisabled();
    expect(button(dialog, 'Cancel')).toBeDisabled();
    await user.click(dialog); // a click on the <dialog> itself is a backdrop click
    expect(dialog).toHaveAttribute('open');
    checking.resolve({ ok: true, review: review() });
    await within(dialog).findByText('Will pay into');

    const saving = deferred<SaveResult>();
    vi.mocked(saveAccountRedirectAction).mockReturnValue(saving.promise);
    await user.click(button(dialog, 'Create redirect'));
    expect(button(dialog, 'Saving…')).toBeDisabled();
    expect(button(dialog, 'Back')).toBeDisabled();
    await user.click(dialog);
    expect(dialog).toHaveAttribute('open');
    saving.resolve({ ok: true });
    await waitFor(() => expect(dialog).not.toHaveAttribute('open'));
  });

  it('changes step in one go: the review never appears with its buttons still busy, nor the form after a refused save', async () => {
    // Every state the dialog passes through, not only the one it settles in.
    const states = async (dialog: HTMLElement, act: () => void, settled: () => Promise<unknown>) => {
      const seen: string[] = [];
      const observer = new MutationObserver(() => { seen.push(dialog.textContent); });
      observer.observe(dialog, { childList: true, subtree: true, characterData: true, attributes: true });
      act();
      await settled();
      observer.disconnect();
      expect(seen).not.toEqual([]);
      return seen;
    };
    const checking = deferred<ReviewResult>();
    vi.mocked(reviewAccountRedirectAction).mockReturnValue(checking.promise);
    const { user, dialog } = await fillNew();
    await user.click(button(dialog, 'Review'));
    const toReview = await states(dialog, () => checking.resolve({ ok: true, review: review() }), () => within(dialog).findByText('Will pay into'));
    expect(toReview.filter((text) => text.includes('Will pay into') && !text.includes('Create redirect'))).toEqual([]);

    const saving = deferred<SaveResult>();
    vi.mocked(saveAccountRedirectAction).mockReturnValue(saving.promise);
    await user.click(button(dialog, 'Create redirect'));
    const refused = await states(dialog, () => saving.resolve({ ok: false, error: 'Treasury is unavailable.' }), () => within(dialog).findByRole('alert'));
    expect(refused.filter((text) => text.includes('Treasury is unavailable.') && text.includes('Saving…'))).toEqual([]);
  });

  it('moves focus to the review when it appears, so a repeated Enter cannot confirm it', async () => {
    const { user, dialog } = await fillNew();
    await user.click(button(dialog, 'Review'));
    expect(await within(dialog).findByRole('group', { name: 'Review' })).toHaveFocus();
    await user.keyboard('{Enter}');
    expect(saveAccountRedirectAction).not.toHaveBeenCalled();

    // Back and the confirming button come next, and the keyboard can still confirm.
    await user.tab();
    expect(button(dialog, 'Back')).toHaveFocus();
    await user.tab();
    expect(button(dialog, 'Create redirect')).toHaveFocus();
    await user.keyboard('{Enter}');
    expect(saveAccountRedirectAction).toHaveBeenCalledTimes(1);
  });

  it('moves focus to the first field of the form on Back', async () => {
    const { user, dialog } = await fillNew();
    await user.click(button(dialog, 'Review'));
    await user.click(await within(dialog).findByRole('button', { name: 'Back' }));
    expect(who(dialog)).toHaveFocus();
  });

  it('ignores the second click of a double-click, which started on Review, on the confirming button', async () => {
    const { user, dialog } = await fillNew();
    await user.click(button(dialog, 'Review'));
    const confirm = await within(dialog).findByRole('button', { name: 'Create redirect' });
    fireEvent.click(confirm, { detail: 2 });
    expect(saveAccountRedirectAction).not.toHaveBeenCalled();
    expect(within(dialog).getByText('Will pay into')).toBeInTheDocument();
    fireEvent.click(confirm, { detail: 1 });
    expect(saveAccountRedirectAction).toHaveBeenCalledTimes(1);
  });

  it('returns focus to the pressed button after a refusal when the browser dropped it, and otherwise leaves focus alone', async () => {
    const checking = deferred<ReviewResult>();
    vi.mocked(reviewAccountRedirectAction).mockReturnValueOnce(checking.promise);
    const { user, dialog } = await fillNew();
    await user.click(button(dialog, 'Review'));
    dropFocusAsChromeDoes();
    expect(await focusWhenRefused(dialog, () => checking.resolve({ ok: false, error: 'Account #201 does not exist.' }))).toBe(button(dialog, 'Review'));
    expect(button(dialog, 'Review')).toHaveFocus();

    // Sent with Enter from the field: focus never left it, and is not taken away.
    vi.mocked(reviewAccountRedirectAction).mockResolvedValueOnce({ ok: false, error: 'Still refused.' });
    await user.click(who(dialog));
    await user.keyboard('{Enter}');
    expect(await within(dialog).findByText('Still refused.')).toBeInTheDocument();
    expect(who(dialog)).toHaveFocus();

    // The same for a refused save.
    await user.click(button(dialog, 'Review'));
    const saving = deferred<SaveResult>();
    vi.mocked(saveAccountRedirectAction).mockReturnValue(saving.promise);
    await user.click(await within(dialog).findByRole('button', { name: 'Create redirect' }));
    dropFocusAsChromeDoes();
    expect(await focusWhenRefused(dialog, () => saving.resolve({ ok: false, error: 'Treasury is unavailable.' }))).toBe(button(dialog, 'Create redirect'));
    expect(button(dialog, 'Create redirect')).toHaveFocus();
  });

  it('starts over when dismissed and opened again', async () => {
    const { user, dialog } = await fillNew('why');
    await user.click(button(dialog, 'Review'));
    await within(dialog).findByText('Will pay into');
    await user.click(dialog);
    expect(screen.queryByRole('dialog')).toBeNull();

    await user.click(screen.getByRole('button', { name: 'New redirect' }));
    expect(who(dialog)).toHaveValue('');
    expect(account(dialog)).toHaveValue('');
    expect(note(dialog)).toHaveValue('');
    expect(saveAccountRedirectAction).not.toHaveBeenCalled();
    expect(navigation.router.refresh).not.toHaveBeenCalled();
  });

  it('forgets a refusal when cancelled and opened again', async () => {
    vi.mocked(reviewAccountRedirectAction).mockResolvedValue({ ok: false, error: 'Account #201 does not exist.' });
    const { user, dialog } = await fillNew();
    await user.click(button(dialog, 'Review'));
    await within(dialog).findByRole('alert');
    await user.click(button(dialog, 'Cancel'));
    expect(screen.queryByRole('dialog')).toBeNull();
    await user.click(screen.getByRole('button', { name: 'New redirect' }));
    expect(within(dialog).queryByRole('alert')).toBeNull();
  });
});

describe('SaveRedirectButton: a player from the name clash list', () => {
  it('fixes the player, preselects the account with their name and reviews by UUID', async () => {
    vi.mocked(reviewAccountRedirectAction).mockResolvedValue({
      ok: true,
      review: review({ player: { uuid: OREGON.uuid, name: 'DCGovernmentOR', known: true, lastSeen: '2024-02-18T10:00:00.000Z' }, target: { accountId: 202, name: 'DCGovernmentOR' }, wallet: { accountId: 212, balance: '$27,219.84' } }),
    });
    render(<SaveRedirectButton targets={TARGETS} player={OREGON} suggestedAccountId={202} />);
    expect(screen.getByRole('button', { name: 'Add redirect for DCGovernmentOR' }).textContent).toBe('Add redirect');
    const { user, dialog } = await open('Add redirect for DCGovernmentOR');
    expect(within(dialog).queryByRole('textbox', { name: 'Player name or UUID' })).toBeNull();
    expect(dialog).toHaveTextContent(`Minecraft account: DCGovernmentOR ${OREGON.uuid}`);
    expect(account(dialog)).toHaveValue('202');

    await user.click(button(dialog, 'Review'));
    expect(reviewAccountRedirectAction).toHaveBeenCalledExactlyOnceWith({ player: OREGON.uuid, accountId: 202, expectedAccountId: null });
    await user.click(await within(dialog).findByRole('button', { name: 'Create redirect' }));
    expect(saveAccountRedirectAction).toHaveBeenCalledExactlyOnceWith({ playerUuid: OREGON.uuid, accountId: 202, note: null, expectedAccountId: null });
  });

  it('moves focus to the government account on Back, the first field when the player is fixed', async () => {
    render(<SaveRedirectButton targets={TARGETS} player={OREGON} suggestedAccountId={202} />);
    const { user, dialog } = await open('Add redirect for DCGovernmentOR');
    await user.click(button(dialog, 'Review'));
    await user.click(await within(dialog).findByRole('button', { name: 'Back' }));
    expect(account(dialog)).toHaveFocus();
  });
});

describe('SaveRedirectButton: a stored redirect', () => {
  const stored = (noteText: string | null = 'Legacy ledger') => review({ current: { accountId: 201, accountName: 'GovInterior', note: noteText } });

  it('opens with the stored target and note, and has nothing to review until one of them changes', async () => {
    render(<SaveRedirectButton targets={TARGETS} player={INTERIOR} current={STORED} />);
    expect(screen.getByRole('button', { name: 'Edit redirect for GovInterior' }).textContent).toBe('Edit');
    const { user, dialog } = await open('Edit redirect for GovInterior');
    expect(account(dialog)).toHaveValue('201');
    expect(choices(dialog)).toEqual(['Choose an account', 'GovInterior (#201)', 'DCGovernmentOR (#202)']);
    expect(note(dialog)).toHaveValue('Legacy ledger');
    expect(button(dialog, 'Review')).toBeDisabled();

    // Spaces around the same note are not a change.
    await user.type(note(dialog), '  ');
    expect(button(dialog, 'Review')).toBeDisabled();
    await user.type(note(dialog), 'x');
    expect(button(dialog, 'Review')).toBeEnabled();
    await user.clear(note(dialog));
    await user.type(note(dialog), 'Legacy ledger');
    expect(button(dialog, 'Review')).toBeDisabled();
    await user.selectOptions(account(dialog), '202');
    expect(button(dialog, 'Review')).toBeEnabled();
  });

  it('treats a stored note that is blank as no note', async () => {
    render(<SaveRedirectButton targets={TARGETS} player={INTERIOR} current={{ ...STORED, note: ' ' }} />);
    const { dialog } = await open('Edit redirect for GovInterior');
    expect(button(dialog, 'Review')).toBeDisabled();
  });

  it('says so when only the note changes, and saves against the target it showed', async () => {
    vi.mocked(reviewAccountRedirectAction).mockResolvedValue({ ok: true, review: stored() });
    render(<SaveRedirectButton targets={TARGETS} player={INTERIOR} current={STORED} />);
    const { user, dialog } = await open('Edit redirect for GovInterior');
    await user.clear(note(dialog));
    await user.type(note(dialog), 'New reason');
    await user.click(button(dialog, 'Review'));
    expect(reviewAccountRedirectAction).toHaveBeenCalledExactlyOnceWith({ player: INTERIOR.uuid, accountId: 201, expectedAccountId: 201 });

    expect(await within(dialog).findByText('Only the note changes.')).toBeInTheDocument();
    expect(fact(dialog, 'Pays into')).toHaveTextContent('GovInterior (#201)');
    expect(fact(dialog, 'Note')).toHaveTextContent('New reason');
    expect(within(dialog).queryByText('Will pay into')).toBeNull();
    expect(within(dialog).queryByText('Pays into now')).toBeNull();
    // Nothing about spending, wallets or game servers changes.
    expect(dialog).not.toHaveTextContent('Whoever controls');
    expect(dialog).not.toHaveTextContent('personal wallet');
    expect(dialog).not.toHaveTextContent('Game servers');

    await user.click(button(dialog, 'Save changes'));
    expect(saveAccountRedirectAction).toHaveBeenCalledExactlyOnceWith({ playerUuid: INTERIOR.uuid, accountId: 201, note: 'New reason', expectedAccountId: 201 });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(navigation.router.refresh).toHaveBeenCalledTimes(1);
  });

  it('shows the old and the new target when it is pointed elsewhere, and can drop the note', async () => {
    vi.mocked(reviewAccountRedirectAction).mockResolvedValue({ ok: true, review: { ...stored(), target: { accountId: 202, name: 'DCGovernmentOR' } } });
    render(<SaveRedirectButton targets={TARGETS} player={INTERIOR} current={STORED} />);
    const { user, dialog } = await open('Edit redirect for GovInterior');
    await user.selectOptions(account(dialog), '202');
    await user.clear(note(dialog));
    await user.click(button(dialog, 'Review'));
    expect(reviewAccountRedirectAction).toHaveBeenCalledExactlyOnceWith({ player: INTERIOR.uuid, accountId: 202, expectedAccountId: 201 });

    expect(await within(dialog).findByText('Pays into now')).toBeInTheDocument();
    expect(fact(dialog, 'Pays into now')).toHaveTextContent('GovInterior (#201)');
    expect(fact(dialog, 'Will pay into')).toHaveTextContent('DCGovernmentOR (#202)');
    expect(dialog).toHaveTextContent('will be able to spend from DCGovernmentOR (#202) through any plugin that pays with Vault');
    expect(dialog).toHaveTextContent('Game servers apply the change within about 30 seconds.');
    // Vault stopped using the wallet when the redirect was created; that does not change now.
    expect(dialog).not.toHaveTextContent('personal wallet');
    expect(within(dialog).queryByText('Only the note changes.')).toBeNull();

    await user.click(button(dialog, 'Save changes'));
    expect(saveAccountRedirectAction).toHaveBeenCalledExactlyOnceWith({ playerUuid: INTERIOR.uuid, accountId: 202, note: null, expectedAccountId: 201 });
  });

  it('still offers a target that has since been archived, marked as such', async () => {
    render(<SaveRedirectButton targets={TARGETS} player={INTERIOR} current={{ accountId: 203, accountLabel: 'GovRetired (#203)', note: null }} />);
    const { dialog } = await open('Edit redirect for GovInterior');
    expect(choices(dialog)).toEqual(['Choose an account', 'GovRetired (#203) (archived)', 'GovInterior (#201)', 'DCGovernmentOR (#202)']);
    expect(account(dialog)).toHaveValue('203');
    expect(note(dialog)).toHaveValue('');
  });

  it('names the redirect by UUID when the player has no name on record', async () => {
    render(<SaveRedirectButton targets={TARGETS} player={NAMELESS} current={STORED} />);
    const { dialog } = await open(`Edit redirect for ${NAMELESS.uuid}`);
    expect(dialog).toHaveTextContent(`Minecraft account: no name on record ${NAMELESS.uuid}`);
  });
});

describe('RemoveRedirectButton', () => {
  function renderRemove() {
    render(<RemoveRedirectButton player={INTERIOR} accountId={201} accountLabel="GovInterior (#201)">
      <p>Vault payments go back to their personal wallet #211.</p>
    </RemoveRedirectButton>);
  }

  it('confirms with what happens next, then removes the redirect it showed', async () => {
    renderRemove();
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(screen.getByRole('button', { name: 'Remove redirect for GovInterior' }).textContent).toBe('Remove');
    const { user, dialog } = await open('Remove redirect for GovInterior', 'Remove redirect for GovInterior?');
    expect(dialog).toHaveAccessibleDescription('Vault stops sending this Minecraft account’s payments to GovInterior (#201).');
    expect(within(dialog).getByText('Vault payments go back to their personal wallet #211.')).toBeInTheDocument();
    expect(dialog).toHaveTextContent('Game servers apply the change within about 30 seconds.');
    expect(removeAccountRedirectAction).not.toHaveBeenCalled();

    await user.click(button(dialog, 'Remove redirect'));
    expect(removeAccountRedirectAction).toHaveBeenCalledExactlyOnceWith({ playerUuid: INTERIOR.uuid, expectedAccountId: 201 });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(navigation.router.refresh).toHaveBeenCalledTimes(1);
  });

  it('stays open with the reason when the removal is refused, and forgets it when opened again', async () => {
    vi.mocked(removeAccountRedirectAction).mockResolvedValue({ ok: false, error: 'This redirect now points at account #202. Refresh before changing it.' });
    renderRemove();
    const { user, dialog } = await open('Remove redirect for GovInterior', 'Remove redirect for GovInterior?');
    await user.click(button(dialog, 'Remove redirect'));
    const alert = await within(dialog).findByRole('alert');
    expect(alert).toHaveTextContent('This redirect now points at account #202. Refresh before changing it.');
    expect(alert).toHaveClass('state-error');
    expect(dialog).toHaveAttribute('open');
    expect(navigation.router.refresh).not.toHaveBeenCalled();

    // A retry does not keep showing the refusal it is retrying.
    const retry = deferred<SaveResult>();
    vi.mocked(removeAccountRedirectAction).mockReturnValue(retry.promise);
    await user.click(button(dialog, 'Remove redirect'));
    expect(within(dialog).queryByRole('alert')).toBeNull();
    retry.resolve({ ok: false, error: 'Treasury is unavailable.' });
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('Treasury is unavailable.');

    await user.click(button(dialog, 'Cancel'));
    expect(screen.queryByRole('dialog')).toBeNull();
    await user.click(screen.getByRole('button', { name: 'Remove redirect for GovInterior' }));
    expect(within(dialog).queryByRole('alert')).toBeNull();
  });

  it('cannot be dismissed while it is removing', async () => {
    const removing = deferred<SaveResult>();
    vi.mocked(removeAccountRedirectAction).mockReturnValue(removing.promise);
    renderRemove();
    const { user, dialog } = await open('Remove redirect for GovInterior', 'Remove redirect for GovInterior?');
    await user.click(button(dialog, 'Remove redirect'));
    expect(button(dialog, 'Removing…')).toBeDisabled();
    expect(button(dialog, 'Cancel')).toBeDisabled();
    await user.click(dialog);
    expect(dialog).toHaveAttribute('open');
    removing.resolve({ ok: true });
    await waitFor(() => expect(dialog).not.toHaveAttribute('open'));
    expect(removeAccountRedirectAction).toHaveBeenCalledTimes(1);
  });

  it('returns focus to the confirming button after a refusal when the browser dropped it', async () => {
    const removing = deferred<SaveResult>();
    vi.mocked(removeAccountRedirectAction).mockReturnValue(removing.promise);
    renderRemove();
    const { user, dialog } = await open('Remove redirect for GovInterior', 'Remove redirect for GovInterior?');
    await user.click(button(dialog, 'Remove redirect'));
    dropFocusAsChromeDoes();
    expect(await focusWhenRefused(dialog, () => removing.resolve({ ok: false, error: 'Treasury is unavailable.' }))).toBe(button(dialog, 'Remove redirect'));
    expect(button(dialog, 'Remove redirect')).toHaveFocus();
  });

  it('removes nothing on Cancel or a click outside', async () => {
    renderRemove();
    const { user, dialog } = await open('Remove redirect for GovInterior', 'Remove redirect for GovInterior?');
    await user.click(button(dialog, 'Cancel'));
    expect(screen.queryByRole('dialog')).toBeNull();
    await user.click(screen.getByRole('button', { name: 'Remove redirect for GovInterior' }));
    await user.click(dialog);
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(removeAccountRedirectAction).not.toHaveBeenCalled();
    expect(navigation.router.refresh).not.toHaveBeenCalled();
  });
});
