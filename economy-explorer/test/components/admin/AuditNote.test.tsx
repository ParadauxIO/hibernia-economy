import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { ActionNote } from '@/components/admin/ActionNote';
import { AccountAdminPanel } from '@/app/admin/accounts/account-admin-panel';
import { MoveMoneyPanel } from '@/app/admin/accounts/move-money-panel';
import { FirmAdminPanel } from '@/app/admin/firms/firm-admin-panel';
import { FirmOperationsPanel } from '@/app/admin/firms/firm-operations-panel';
import { RevokeButton } from '@/app/admin/api-keys/revoke-button';
import { RotateButton } from '@/app/admin/api-keys/rotate-button';
import { LimitDialog } from '@/app/admin/api-keys/limit-dialog';
import { CreateAdminWebhookForm } from '@/app/admin/webhooks/create-admin-webhook-form';
import { AdminWebhookRowActions } from '@/app/admin/webhooks/admin-webhook-row-actions';
import { WebhookEditor } from '@/app/admin/webhooks/[id]/webhook-editor';
import { RemoveRedirectButton } from '@/app/admin/account-redirects/RedirectForms';
import { Control } from '@/components/oversight/Control';
import * as accounts from '@/lib/actions/admin-accounts';
import * as firms from '@/lib/actions/admin-firms';
import * as keys from '@/lib/actions/admin';
import * as hooks from '@/lib/actions/webhooks';
import * as redirects from '@/lib/actions/accountRedirects';
import * as oversight from '@/lib/actions/oversight';
import { resetNavigation } from '../next-navigation';
import { setViewer } from '../viewer';

vi.mock('next/navigation', () => import('../next-navigation'));
vi.mock('@/lib/actions/admin-accounts', () => ({ renameAccountAction: vi.fn(), changeAccountOwnerAction: vi.fn(), archiveAccountAction: vi.fn(), unarchiveAccountAction: vi.fn(), adminTransferAction: vi.fn() }));
vi.mock('@/lib/actions/admin-firms', () => ({ renameFirmAction: vi.fn(), updateFirmDetailsAction: vi.fn(), disbandFirmAction: vi.fn(), operateFirmAction: vi.fn() }));
vi.mock('@/lib/actions/admin', () => ({ revokeApiKeyAction: vi.fn(), rotateApiKeyAction: vi.fn(), setRateLimitAction: vi.fn() }));
vi.mock('@/lib/actions/webhooks', () => ({ adminCreateWebhookAction: vi.fn(), adminSetWebhookActiveAction: vi.fn(), adminDeleteWebhookAction: vi.fn(), adminRotateWebhookSecretAction: vi.fn(), adminSetWebhookUrlAction: vi.fn() }));
vi.mock('@/lib/actions/accountRedirects', () => ({ reviewAccountRedirectAction: vi.fn(), saveAccountRedirectAction: vi.fn(), removeAccountRedirectAction: vi.fn() }));
vi.mock('@/lib/actions/oversight', () => ({ saveOversight: vi.fn() }));

const NOTE = 'The change was made, but it could not be recorded in the audit log. Check the audit log before repeating it.';
const noteEl = () => screen.getByText(NOTE);
const noNote = () => expect(screen.queryByText(NOTE)).toBeNull();

beforeEach(() => {
  vi.clearAllMocks();
  vi.spyOn(window, 'confirm').mockReturnValue(true);
  resetNavigation('/admin');
  setViewer('admin');
});

describe('ActionNote', () => {
  it('renders nothing without a note', () => {
    const { container } = render(<ActionNote note={null} />);
    expect(container).toBeEmptyDOMElement();
  });

  it('shows the note as a status, not an alert', () => {
    render(<ActionNote note={NOTE} />);
    expect(noteEl()).toHaveAttribute('role', 'status');
  });
});

describe('admin clients show a success-with-note', () => {
  it('account rename', async () => {
    vi.mocked(accounts.renameAccountAction).mockResolvedValue({ ok: true, note: NOTE });
    const user = userEvent.setup();
    render(<AccountAdminPanel accountId={7} displayName="Old" archived={false} />);
    await user.type(screen.getByRole('textbox', { name: 'Display name' }), '!');
    await user.click(screen.getByRole('button', { name: 'Rename' }));
    expect(await screen.findByText('Renamed.')).toBeInTheDocument();
    expect(noteEl()).toBeInTheDocument();
  });

  it('account rename without a note shows none', async () => {
    vi.mocked(accounts.renameAccountAction).mockResolvedValue({ ok: true });
    const user = userEvent.setup();
    render(<AccountAdminPanel accountId={7} displayName="Old" archived={false} />);
    await user.type(screen.getByRole('textbox', { name: 'Display name' }), '!');
    await user.click(screen.getByRole('button', { name: 'Rename' }));
    await screen.findByText('Renamed.');
    noNote();
  });

  it('account transfer', async () => {
    vi.mocked(accounts.adminTransferAction).mockResolvedValue({ ok: true, note: NOTE, result: { txnId: 9 } as never });
    const user = userEvent.setup();
    render(<MoveMoneyPanel disabled={false} />);
    await user.type(screen.getByPlaceholderText('From account #'), '1');
    await user.type(screen.getByPlaceholderText('To account #'), '2');
    await user.type(screen.getByPlaceholderText('Amount'), '5');
    await user.click(screen.getByRole('button', { name: 'Transfer' }));
    expect(await screen.findByText(/txn #9/)).toBeInTheDocument();
    expect(noteEl()).toBeInTheDocument();
  });

  it('firm rename', async () => {
    vi.mocked(firms.renameFirmAction).mockResolvedValue({ ok: true, note: NOTE, result: { displayName: 'New' } as never });
    const user = userEvent.setup();
    render(<FirmAdminPanel firmId={1} name="Acme" totalBalance="10.00" discordUrl={null} hqRegion={null} disabled={false} />);
    await user.clear(screen.getByRole('textbox', { name: 'New firm name' }));
    await user.type(screen.getByRole('textbox', { name: 'New firm name' }), 'New');
    await user.click(screen.getByRole('button', { name: 'Rename' }));
    expect(await screen.findByText(/Renamed to/)).toBeInTheDocument();
    expect(noteEl()).toBeInTheDocument();
  });

  it('firm operation', async () => {
    vi.mocked(firms.operateFirmAction).mockResolvedValue({ ok: true, note: NOTE, result: { accountIds: [] } as never });
    const user = userEvent.setup();
    render(<FirmOperationsPanel firmId={1} name="Acme" archived={false} nameReleased={false} taxExempt={false} disabled={false} />);
    await user.click(screen.getByRole('button', { name: 'Exempt from balance tax' }));
    expect(await screen.findByText('Saved.')).toBeInTheDocument();
    expect(noteEl()).toBeInTheDocument();
  });

  it('API key revoke and rotate', async () => {
    vi.mocked(keys.revokeApiKeyAction).mockResolvedValue({ ok: true, note: NOTE });
    vi.mocked(keys.rotateApiKeyAction).mockResolvedValue({ ok: true, note: NOTE });
    const user = userEvent.setup();
    const { unmount } = render(<RevokeButton keyId={3} />);
    await user.click(screen.getByRole('button', { name: 'Revoke key 3' }));
    expect(await screen.findByText(NOTE)).toBeInTheDocument();
    unmount();
    render(<RotateButton keyId={3} />);
    await user.click(screen.getByRole('button', { name: 'Rotate key 3' }));
    expect(await screen.findByText(NOTE)).toBeInTheDocument();
  });

  it('rate limit, after the dialog closes', async () => {
    vi.mocked(keys.setRateLimitAction).mockResolvedValue({ ok: true, note: NOTE });
    const user = userEvent.setup();
    render(<LimitDialog ownerUuid="u" ownerName="Owner" currentMultiplier="1" />);
    await user.click(screen.getByRole('button', { name: 'Limit' }));
    await user.click(await screen.findByRole('button', { name: 'Save' }));
    await waitFor(() => expect(noteEl()).toBeInTheDocument());
  });

  it('webhook create keeps the secret and shows the note', async () => {
    vi.mocked(hooks.adminCreateWebhookAction).mockResolvedValue({ ok: true, secret: 'abc123secret', note: NOTE });
    const user = userEvent.setup();
    render(<CreateAdminWebhookForm />);
    await user.type(screen.getByPlaceholderText('Account #'), '4');
    await user.type(screen.getByPlaceholderText('https://endpoint.example.com/hook'), 'https://example.com/h');
    await user.click(screen.getByRole('button', { name: 'Create' }));
    expect(await screen.findByText('abc123secret')).toBeInTheDocument();
    expect(noteEl()).toBeInTheDocument();
  });

  it('webhook pause, and a delete whose row stays so the note is not lost', async () => {
    vi.mocked(hooks.adminSetWebhookActiveAction).mockResolvedValue({ ok: true, note: NOTE });
    vi.mocked(hooks.adminDeleteWebhookAction).mockResolvedValue({ ok: true, note: NOTE });
    const user = userEvent.setup();
    const { unmount } = render(<AdminWebhookRowActions id={5} active url="https://example.com" />);
    await user.click(screen.getByRole('button', { name: 'Pause webhook 5' }));
    expect(await screen.findByText(NOTE)).toBeInTheDocument();
    unmount();
    render(<AdminWebhookRowActions id={5} active url="https://example.com" />);
    await user.click(screen.getByRole('button', { name: 'Delete webhook 5' }));
    expect(await screen.findByText(NOTE)).toBeInTheDocument();
  });

  it('webhook secret rotation keeps the secret and shows the note', async () => {
    vi.mocked(hooks.adminRotateWebhookSecretAction).mockResolvedValue({ ok: true, secret: 'rotated-secret', note: NOTE });
    const user = userEvent.setup();
    render(<WebhookEditor id={5} url="https://example.com" disabled={false} />);
    await user.click(screen.getByRole('button', { name: 'Rotate secret' }));
    expect(await screen.findByText('rotated-secret')).toBeInTheDocument();
    expect(noteEl()).toBeInTheDocument();
  });

  it('account redirect removal, after the dialog closes', async () => {
    vi.mocked(redirects.removeAccountRedirectAction).mockResolvedValue({ ok: true, note: NOTE });
    const user = userEvent.setup();
    render(<RemoveRedirectButton player={{ uuid: '11111111-1111-4111-8111-111111111111', name: 'Gov' }} accountId={201} accountLabel="Gov (#201)"><p>detail</p></RemoveRedirectButton>);
    await user.click(screen.getByRole('button', { name: 'Remove redirect for Gov' }));
    await user.click(await screen.findByRole('button', { name: 'Remove redirect' }));
    await waitFor(() => expect(noteEl()).toBeInTheDocument());
  });

  it('oversight change', async () => {
    vi.mocked(oversight.saveOversight).mockResolvedValue({ error: null, note: NOTE });
    const user = userEvent.setup();
    render(<Control id="9" type="limits" revision={1} payment="" daily="" />);
    await user.type(screen.getByPlaceholderText('Required for audit'), 'because');
    await user.click(screen.getByRole('button', { name: 'Save change' }));
    expect(await screen.findByText('Saved.')).toBeInTheDocument();
    expect(noteEl()).toBeInTheDocument();
  });
});
