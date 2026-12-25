import { Profiler, type ReactElement } from 'react';
import { fireEvent, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { BulkFix, NameFixes, RowFix } from '@/app/admin/names/name-fixes';
import { applyNameFixesAction, previewNameFixesAction, type ApplyResult, type PreviewResult } from '@/lib/actions/admin-names';

vi.mock('@/lib/actions/admin-names', () => ({ previewNameFixesAction: vi.fn(), applyNameFixesAction: vi.fn() }));

type Preview = Extract<PreviewResult, { ok: true }>;
type Applied = Extract<ApplyResult, { ok: true }>;

const ROW_KEY = 'firm-player:100';

function renamePreview(over: Partial<Preview> = {}): Preview {
  return {
    ok: true,
    action: 'rename-firm',
    plan: { fixes: [{ firmId: 100, firmName: 'Tilly', action: 'rename-firm', newName: 'Tilly-Firm' }], skipped: [] },
    matching: 1,
    capped: false,
    cap: 200,
    confirmation: 'Tilly',
    single: true,
    ...over,
  };
}

function applied(over: Partial<Applied> = {}): Applied {
  return {
    ok: true,
    results: [{ firmId: 100, firmName: 'Tilly', action: 'rename-firm', newName: 'Tilly-Firm', status: 'applied', labels: { state: 'renamed', accountIds: [400] } }],
    applied: 1,
    failed: 0,
    changed: 0,
    notAttempted: 0,
    ...over,
  };
}

function deferred<T>(): { promise: Promise<T>; resolve: (v: T) => void } {
  let resolve: (v: T) => void = () => {};
  const promise = new Promise<T>((r) => {
    resolve = r;
  });
  return { promise, resolve };
}

const row = <RowFix rowKey={ROW_KEY} action="rename-firm" firmName="Tilly" suggestedName="Tilly-Firm" disabledReason={null} />;

function dialog(): HTMLElement {
  const el = document.querySelector('dialog');
  if (!el) throw new Error('no dialog');
  return el;
}

/** Opens the row's dialog and waits for its dry run. */
async function openRow(ui = <NameFixes>{row}</NameFixes>) {
  const user = userEvent.setup();
  const view = render(ui);
  await user.click(screen.getByRole('button', { name: 'Rename Tilly' }));
  await screen.findByText('1 firm will be renamed');
  return { user, ...view };
}

/**
 * Wraps `ui` so that `read` runs after every render React commits, and collects
 * what it returns. A query that waits (findBy) only sees the screen now and
 * then; this sees each state the dialog passes through, however briefly.
 */
function everyRender<T>(ui: ReactElement, read: () => T | null): { ui: ReactElement; seen: T[] } {
  const seen: T[] = [];
  const record = () => {
    const value = read();
    if (value !== null) seen.push(value);
  };
  return { seen, ui: <Profiler id="name-fixes" onRender={record}>{ui}</Profiler> };
}

beforeEach(() => {
  vi.mocked(previewNameFixesAction).mockReset().mockResolvedValue(renamePreview());
  vi.mocked(applyNameFixesAction).mockReset().mockResolvedValue(applied());
});

describe('a row fix', () => {
  it('runs the dry run with the suggested name when it opens, and shows what would change', async () => {
    await openRow();
    expect(previewNameFixesAction).toHaveBeenCalledExactlyOnceWith({ kind: 'row', key: ROW_KEY, newName: 'Tilly-Firm' });
    expect(screen.getByRole('textbox', { name: 'New name' })).toHaveValue('Tilly-Firm');
    const list = screen.getByRole('list', { name: 'Firms to rename' });
    expect(within(list).getByRole('listitem')).toHaveTextContent('Tilly #100 to Tilly-Firm');
    expect(applyNameFixesAction).not.toHaveBeenCalled();
  });

  it('applies nothing until the firm name is retyped exactly', async () => {
    const { user } = await openRow();
    const confirm = screen.getByRole('textbox', { name: 'Retype Tilly to confirm' });
    const apply = screen.getByRole('button', { name: 'Rename 1' });
    expect(apply).toBeDisabled();
    await user.type(confirm, 'tilly');
    expect(apply).toBeDisabled();
    await user.clear(confirm);
    await user.type(confirm, 'Tilly');
    expect(apply).toBeEnabled();
  });

  it('sends the previewed plan with the confirmation, then shows the result in place of the plan', async () => {
    const { user } = await openRow();
    await user.type(screen.getByRole('textbox', { name: 'Retype Tilly to confirm' }), 'Tilly');
    await user.click(screen.getByRole('button', { name: 'Rename 1' }));
    expect(await screen.findByRole('status')).toHaveTextContent('1 applied, 0 failed, 0 changed since the preview. 1 corporate account label was renamed with them.');
    expect(applyNameFixesAction).toHaveBeenCalledExactlyOnceWith({
      selection: { kind: 'row', key: ROW_KEY, newName: 'Tilly-Firm' },
      expected: [{ firmId: 100, action: 'rename-firm', newName: 'Tilly-Firm' }],
      confirmation: 'Tilly',
    });
    // The plan, the name field and "nothing changes until you confirm" belong to before the change.
    expect(screen.queryByText('1 firm will be renamed')).toBeNull();
    expect(screen.queryByRole('textbox', { name: 'New name' })).toBeNull();
    expect(screen.queryByText(/Nothing changes until you confirm/)).toBeNull();
    expect(screen.queryByRole('button', { name: /^Rename \d/ })).toBeNull();
    await user.click(screen.getByRole('button', { name: 'Close' }));
    expect(document.querySelector('dialog')).toBeNull();
  });

  it('keeps the result on screen when the fixed row has left the list', async () => {
    // Applying a fix refreshes the list, and a fixed firm no longer clashes: its
    // row, and the button that opened the dialog, are gone before the result arrives.
    const pending = deferred<ApplyResult>();
    vi.mocked(applyNameFixesAction).mockReturnValue(pending.promise);
    const { user, rerender } = await openRow();
    await user.type(screen.getByRole('textbox', { name: 'Retype Tilly to confirm' }), 'Tilly');
    await user.click(screen.getByRole('button', { name: 'Rename 1' }));
    rerender(<NameFixes><p>No clashes.</p></NameFixes>);
    expect(screen.queryByRole('button', { name: 'Rename Tilly' })).toBeNull();
    pending.resolve(applied());
    expect(await screen.findByRole('status')).toHaveTextContent('1 applied, 0 failed, 0 changed since the preview.');
    expect(within(dialog()).getByRole('heading', { name: 'Rename Tilly' })).toBeInTheDocument();
  });

  it('checks a typed name again before it can be applied', async () => {
    const { user } = await openRow();
    const name = screen.getByRole('textbox', { name: 'New name' });
    await user.clear(name);
    await user.type(name, '  Parks ');
    // The plan on screen was for the old name: it is withdrawn with its confirmation.
    expect(screen.queryByText('1 firm will be renamed')).toBeNull();
    expect(screen.queryByRole('textbox', { name: /to confirm$/ })).toBeNull();
    expect(screen.getByRole('button', { name: 'Rename' })).toBeDisabled();

    vi.mocked(previewNameFixesAction).mockResolvedValue(renamePreview({
      plan: { fixes: [], skipped: [{ firmId: 100, firmName: 'Tilly', action: 'rename-firm', reason: 'name-taken', message: '"Parks" is already held by government account #205. Choose another name.' }] },
    }));
    await user.click(screen.getByRole('button', { name: 'Check name' }));
    expect(await screen.findByText('0 firms will be renamed')).toBeInTheDocument();
    expect(previewNameFixesAction).toHaveBeenLastCalledWith({ kind: 'row', key: ROW_KEY, newName: 'Parks' });
    expect(within(screen.getByRole('list', { name: 'Skipped firms' })).getByRole('listitem')).toHaveTextContent('Tilly #100. "Parks" is already held by government account #205. Choose another name.');
    // Nothing to apply, so nothing to confirm.
    expect(screen.queryByRole('textbox', { name: /to confirm$/ })).toBeNull();
    expect(screen.getByRole('button', { name: 'Rename 0' })).toBeDisabled();
    expect(applyNameFixesAction).not.toHaveBeenCalled();
  });

  it('sends no name when the field is left empty, so the server falls back to its own suggestion', async () => {
    const { user } = await openRow();
    await user.clear(screen.getByRole('textbox', { name: 'New name' }));
    await user.click(screen.getByRole('button', { name: 'Check name' }));
    await screen.findByText('1 firm will be renamed');
    expect(previewNameFixesAction).toHaveBeenLastCalledWith({ kind: 'row', key: ROW_KEY, newName: null });
  });

  it('shows why the dry run failed and offers nothing to apply', async () => {
    vi.mocked(previewNameFixesAction).mockResolvedValue({ ok: false, error: 'That row is no longer in the list.' });
    const user = userEvent.setup();
    render(<NameFixes>{row}</NameFixes>);
    await user.click(screen.getByRole('button', { name: 'Rename Tilly' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('That row is no longer in the list.');
    expect(screen.getByRole('button', { name: 'Rename' })).toBeDisabled();
    expect(screen.queryByRole('textbox', { name: /to confirm$/ })).toBeNull();
  });

  it('keeps the plan and shows the error when the apply is refused', async () => {
    vi.mocked(applyNameFixesAction).mockResolvedValue({ ok: false, error: 'The list changed since the preview. Review it again.' });
    const { user } = await openRow();
    await user.type(screen.getByRole('textbox', { name: 'Retype Tilly to confirm' }), 'Tilly');
    await user.click(screen.getByRole('button', { name: 'Rename 1' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('The list changed since the preview. Review it again.');
    expect(screen.getByText('1 firm will be renamed')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Cancel' })).toBeEnabled();
  });

  it('shows the dry run and the button that confirms it in the same render', async () => {
    // The dry run used to be on screen one render before the dialog stopped being
    // busy, over a disabled "Working…" button, and a test that looked then failed.
    const { ui, seen } = everyRender(<NameFixes>{row}</NameFixes>, () =>
      screen.queryByText('1 firm will be renamed') ? within(dialog()).getAllByRole('button').map((b) => `${b.textContent}${(b as HTMLButtonElement).disabled ? ' (disabled)' : ''}`) : null);
    await openRow(ui);
    await screen.findByRole('button', { name: 'Rename 1' });
    expect(seen.length).toBeGreaterThan(0);
    for (const buttons of seen) expect(buttons).toEqual(['Check name', 'Cancel', 'Rename 1 (disabled)']);
  });

  it('shows the result and a Close button that works in the same render', async () => {
    const { ui, seen } = everyRender(<NameFixes>{row}</NameFixes>, () =>
      screen.queryByText(/1 applied/) ? within(dialog()).getAllByRole('button').map((b) => `${b.textContent}${(b as HTMLButtonElement).disabled ? ' (disabled)' : ''}`) : null);
    const { user } = await openRow(ui);
    await user.type(screen.getByRole('textbox', { name: 'Retype Tilly to confirm' }), 'Tilly');
    await user.click(screen.getByRole('button', { name: 'Rename 1' }));
    await screen.findByRole('status');
    expect(seen.length).toBeGreaterThan(0);
    for (const buttons of seen) expect(buttons.filter((b) => b.endsWith('(disabled)'))).toEqual([]);
  });

  it('stays open while the changes are being made', async () => {
    const pending = deferred<ApplyResult>();
    vi.mocked(applyNameFixesAction).mockReturnValue(pending.promise);
    const { user } = await openRow();
    await user.type(screen.getByRole('textbox', { name: 'Retype Tilly to confirm' }), 'Tilly');
    await user.click(screen.getByRole('button', { name: 'Rename 1' }));
    expect(screen.getByRole('button', { name: 'Working…' })).toBeDisabled();
    expect(screen.getByRole('button', { name: 'Cancel' })).toBeDisabled();
    // Escape and a backdrop click would otherwise close it and lose the result.
    fireEvent(dialog(), new Event('cancel', { cancelable: true }));
    await user.click(dialog());
    expect(within(dialog()).getByRole('heading', { name: 'Rename Tilly' })).toBeInTheDocument();
    pending.resolve(applied());
    expect(await screen.findByRole('status')).toHaveTextContent('1 applied');
  });

  it('closes on Cancel without applying, and starts clean the next time', async () => {
    const { user } = await openRow();
    await user.type(screen.getByRole('textbox', { name: 'Retype Tilly to confirm' }), 'Tilly');
    await user.click(screen.getByRole('button', { name: 'Cancel' }));
    expect(document.querySelector('dialog')).toBeNull();
    expect(applyNameFixesAction).not.toHaveBeenCalled();
    await user.click(screen.getByRole('button', { name: 'Rename Tilly' }));
    await screen.findByText('1 firm will be renamed');
    expect(screen.getByRole('textbox', { name: 'Retype Tilly to confirm' })).toHaveValue('');
    expect(previewNameFixesAction).toHaveBeenCalledTimes(2);
  });

  it('releases a name with no name field', async () => {
    vi.mocked(previewNameFixesAction).mockResolvedValue(renamePreview({
      action: 'release-name',
      plan: { fixes: [{ firmId: 102, firmName: 'Quill', action: 'release-name', newName: null }], skipped: [] },
      confirmation: 'Quill',
    }));
    const user = userEvent.setup();
    render(<NameFixes><RowFix rowKey="firm-player:102" action="release-name" firmName="Quill" suggestedName={null} disabledReason={null} /></NameFixes>);
    await user.click(screen.getByRole('button', { name: 'Release Quill' }));
    expect(await screen.findByText('1 firm will have the name released')).toBeInTheDocument();
    expect(previewNameFixesAction).toHaveBeenCalledExactlyOnceWith({ kind: 'row', key: 'firm-player:102' });
    expect(screen.queryByRole('textbox', { name: 'New name' })).toBeNull();
    expect(within(screen.getByRole('list', { name: 'Names to release' })).getByRole('listitem')).toHaveTextContent('Quill #102');
    expect(screen.getByRole('button', { name: 'Release 1' })).toBeDisabled();
  });

  it('is disabled with its reason beside it when the fix is unavailable', async () => {
    const user = userEvent.setup();
    render(<NameFixes><RowFix rowKey={ROW_KEY} action="rename-firm" firmName="Tilly" suggestedName="Tilly-Firm" disabledReason="You lack firm.rename." /></NameFixes>);
    const button = screen.getByRole('button', { name: 'Rename Tilly' });
    expect(button).toBeDisabled();
    expect(screen.getByText('You lack firm.rename.')).toBeInTheDocument();
    await user.click(button);
    expect(previewNameFixesAction).not.toHaveBeenCalled();
  });

  it('is disabled outside the names page, where there is no dialog to open', () => {
    render(row);
    expect(screen.getByRole('button', { name: 'Rename Tilly' })).toBeDisabled();
  });
});

describe('a bulk fix', () => {
  const bulkPreview = renamePreview({
    plan: {
      fixes: [
        { firmId: 101, firmName: 'MARLOW', action: 'rename-firm', newName: 'MARLOW-Firm-101' },
        { firmId: 104, firmName: 'treasury board', action: 'rename-firm', newName: 'treasury board-Firm' },
      ],
      skipped: [{ firmId: 107, firmName: null, action: 'rename-firm', reason: 'no-suggestion', message: 'No free name fits. Choose a new name on this firm\'s row.' }],
    },
    matching: 3,
    confirmation: 'RENAME 2 FIRMS',
    single: false,
  });
  const bulk = <NameFixes><BulkFix action="rename-firm" count={3} query="f=action%3Arename-firm" disabledReason={null} /></NameFixes>;

  it('asks the server for the rows matching the filters, and for a phrase naming the count', async () => {
    vi.mocked(previewNameFixesAction).mockResolvedValue(bulkPreview);
    const user = userEvent.setup();
    render(bulk);
    await user.click(screen.getByRole('button', { name: 'Rename 3 firms matching the current filters' }));
    expect(await screen.findByText('2 firms will be renamed')).toBeInTheDocument();
    expect(previewNameFixesAction).toHaveBeenCalledExactlyOnceWith({ kind: 'bulk', action: 'rename-firm', query: 'f=action%3Arename-firm' });
    expect(screen.queryByRole('textbox', { name: 'New name' })).toBeNull();
    expect(screen.getByText('1 will be skipped')).toBeInTheDocument();
    expect(within(screen.getByRole('list', { name: 'Skipped firms' })).getByRole('listitem')).toHaveTextContent('Firm #107 #107. No free name fits.');
    expect(screen.queryByRole('note')).toBeNull();

    const apply = screen.getByRole('button', { name: 'Rename 2' });
    await user.type(screen.getByRole('textbox', { name: 'Type RENAME 2 FIRMS to confirm' }), 'RENAME 3 FIRMS');
    expect(apply).toBeDisabled();
    await user.clear(screen.getByRole('textbox', { name: 'Type RENAME 2 FIRMS to confirm' }));
    await user.type(screen.getByRole('textbox', { name: 'Type RENAME 2 FIRMS to confirm' }), 'RENAME 2 FIRMS');
    await user.click(apply);
    await screen.findByRole('status');
    expect(applyNameFixesAction).toHaveBeenCalledExactlyOnceWith({
      selection: { kind: 'bulk', action: 'rename-firm', query: 'f=action%3Arename-firm' },
      expected: [
        { firmId: 101, action: 'rename-firm', newName: 'MARLOW-Firm-101' },
        { firmId: 104, action: 'rename-firm', newName: 'treasury board-Firm' },
      ],
      confirmation: 'RENAME 2 FIRMS',
    });
  });

  it('says so when more firms match than one request may change', async () => {
    vi.mocked(previewNameFixesAction).mockResolvedValue({ ...bulkPreview, matching: 1234, capped: true });
    const user = userEvent.setup();
    render(bulk);
    await user.click(screen.getByRole('button', { name: 'Rename 3 firms matching the current filters' }));
    expect(await screen.findByRole('note')).toHaveTextContent('1,234 firms match. A single request changes at most 200, so only the first 200 are included. Apply this, then open it again for the rest.');
  });

  it.each([
    ['rename-firm', 1, 'Rename 1 firm'],
    ['rename-firm', 1200, 'Rename 1,200 firms'],
    ['release-name', 1, 'Release 1 name'],
    ['release-name', 2, 'Release 2 names'],
  ] as const)('labels %s for %d as "%s"', (action, count, label) => {
    render(<NameFixes><BulkFix action={action} count={count} query="" disabledReason={null} /></NameFixes>);
    expect(screen.getByRole('button', { name: `${label} matching the current filters` })).toHaveTextContent(label);
  });

  async function applyBulk(result: Applied) {
    vi.mocked(previewNameFixesAction).mockResolvedValue(bulkPreview);
    vi.mocked(applyNameFixesAction).mockResolvedValue(result);
    const user = userEvent.setup();
    render(bulk);
    await user.click(screen.getByRole('button', { name: 'Rename 3 firms matching the current filters' }));
    await user.type(await screen.findByRole('textbox', { name: 'Type RENAME 2 FIRMS to confirm' }), 'RENAME 2 FIRMS');
    await user.click(screen.getByRole('button', { name: 'Rename 2' }));
    return screen.findByRole('status');
  }

  it('lists the firms that failed or changed, with the reason for each', async () => {
    const status = await applyBulk({
      ok: true,
      results: [
        { firmId: 101, firmName: 'MARLOW', action: 'rename-firm', newName: 'MARLOW-Firm-101', status: 'failed', error: 'Name is reserved', httpStatus: 409, code: 'NAME_RESERVED' },
        { firmId: 104, firmName: 'treasury board', action: 'rename-firm', newName: 'treasury board-Firm', status: 'changed', message: 'No longer clashes. Nothing to do.' },
      ],
      applied: 0,
      failed: 1,
      changed: 1,
      notAttempted: 0,
    });
    expect(status).toHaveTextContent('0 applied, 1 failed, 1 changed since the preview.');
    const items = within(screen.getByRole('list', { name: 'Firms not changed' })).getAllByRole('listitem');
    expect(items.map((li) => li.textContent)).toEqual([
      'MARLOW #101. Failed: Name is reserved (HTTP 409, NAME_RESERVED)',
      'treasury board #104. No longer clashes. Nothing to do.',
    ]);
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('reports a failure that never reached the API without an HTTP status', async () => {
    await applyBulk({
      ok: true,
      results: [{ firmId: 101, firmName: 'MARLOW', action: 'rename-firm', newName: 'MARLOW-Firm-101', status: 'failed', error: 'fetch failed', httpStatus: null, code: null }],
      applied: 0,
      failed: 1,
      changed: 0,
      notAttempted: 0,
    });
    expect(within(screen.getByRole('list', { name: 'Firms not changed' })).getByRole('listitem')).toHaveTextContent(/^MARLOW #101\. Failed: fetch failed$/);
  });

  it('warns that an older API renamed a firm without its label, and that the rest were left alone', async () => {
    const message = 'Not attempted: the Treasury API is older than this page and does not rename account labels. Update the API, then run this again.';
    const status = await applyBulk({
      ok: true,
      results: [
        { firmId: 101, firmName: 'MARLOW', action: 'rename-firm', newName: 'MARLOW-Firm-101', status: 'applied', labels: { state: 'unconfirmed' } },
        { firmId: 104, firmName: 'treasury board', action: 'rename-firm', newName: 'treasury board-Firm', status: 'not-attempted', message },
      ],
      applied: 1,
      failed: 0,
      changed: 0,
      notAttempted: 1,
    });
    expect(status).toHaveTextContent('1 applied, 0 failed, 0 changed since the preview, 1 not attempted.');
    expect(status).not.toHaveTextContent('renamed with them');
    expect(screen.getByRole('alert')).toHaveTextContent('A firm was renamed, but its corporate account label was not: the Treasury API did not report a label rename, so it is older than this page. Rename the label from the account\'s page. Firms: #101. The remaining firms were left alone. Update the API before trying again.');
    expect(within(screen.getByRole('list', { name: 'Firms not changed' })).getByRole('listitem')).toHaveTextContent(`treasury board #104. ${message}`);
  });

  it('counts the labels renamed across firms, and says when the audit log missed a change', async () => {
    const status = await applyBulk({
      ok: true,
      results: [
        { firmId: 101, firmName: 'MARLOW', action: 'rename-firm', newName: 'MARLOW-Firm-101', status: 'applied', labels: { state: 'renamed', accountIds: [401, 402] }, warning: 'audit insert failed' },
        { firmId: 104, firmName: 'treasury board', action: 'rename-firm', newName: 'treasury board-Firm', status: 'applied', labels: { state: 'renamed', accountIds: [] } },
      ],
      applied: 2,
      failed: 0,
      changed: 0,
      notAttempted: 0,
    });
    expect(status).toHaveTextContent('2 applied, 0 failed, 0 changed since the preview. 2 corporate account labels were renamed with them.');
    expect(screen.getByRole('alert')).toHaveTextContent('The audit log could not record 1 of the changes: #101. They were still made.');
    expect(screen.queryByRole('list', { name: 'Firms not changed' })).toBeNull();
  });
});
