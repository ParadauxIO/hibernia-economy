'use client';

import { createContext, useContext, useState, useTransition, type ReactNode } from 'react';
import { Dialog } from '@democracycraft/design-system/popover';
import {
  applyNameFixesAction,
  previewNameFixesAction,
  type ApplyResult,
  type FixResult,
  type PreviewResult,
} from '@/lib/actions/admin-names';
import type { FixAction, FixSelection } from '@/lib/names/fixes';
import styles from '../admin.module.css';

// The Rename and Release controls of Admin → Names (PAR-501). Every control
// opens the same dialog: it runs the dry run when it opens, shows what will
// change and what will be skipped, asks for the typed confirmation, applies,
// and lists the outcome.

type Selection = FixSelection;

const VERB: Record<FixAction, string> = { 'rename-firm': 'Rename', 'release-name': 'Release' };

function Plan({ preview }: { preview: Extract<PreviewResult, { ok: true }> }) {
  const { plan, action, matching, capped, cap } = preview;
  const rename = action === 'rename-firm';
  return (
    <div className={styles.stack}>
      {capped && (
        <p role="note">
          {`${matching.toLocaleString('en-US')} firms match. A single request changes at most ${cap}, so only the first ${cap} are included. Apply this, then open it again for the rest.`}
        </p>
      )}
      <div>
        <p><strong>{`${plan.fixes.length.toLocaleString('en-US')} ${plan.fixes.length === 1 ? 'firm' : 'firms'} will ${rename ? 'be renamed' : 'have the name released'}`}</strong></p>
        {plan.fixes.length > 0 && (
          <ul className={styles.fixList} tabIndex={0} aria-label={rename ? 'Firms to rename' : 'Names to release'}>
            {plan.fixes.map((f) => (
              <li key={f.firmId}>
                <span className="mono">{f.firmName}</span>
                <span className="dt-sub">{` #${f.firmId}`}</span>
                {f.newName ? <>{' to '}<span className="mono">{f.newName}</span></> : null}
              </li>
            ))}
          </ul>
        )}
        {rename && plan.fixes.length > 0 && (
          <p className={styles.hint}>
            {'Each firm\'s corporate account label is renamed too when it still carries the old name, for example '}
            <span className="mono">Acme Corporate Account</span>.
          </p>
        )}
      </div>
      {plan.skipped.length > 0 && (
        <div>
          <p><strong>{`${plan.skipped.length.toLocaleString('en-US')} will be skipped`}</strong></p>
          <ul className={styles.fixList} tabIndex={0} aria-label="Skipped firms">
            {plan.skipped.map((s) => (
              <li key={s.firmId}>
                <span className="mono">{s.firmName ?? `Firm #${s.firmId}`}</span>
                <span className="dt-sub">{` #${s.firmId}. `}</span>
                {s.message}
              </li>
            ))}
          </ul>
        </div>
      )}
    </div>
  );
}

function Outcome({ outcome }: { outcome: Extract<ApplyResult, { ok: true }> }) {
  const unconfirmed = outcome.results.filter((r) => r.status === 'applied' && r.labels?.state === 'unconfirmed');
  const relabelled = outcome.results.reduce((n, r) => n + (r.status === 'applied' && r.labels?.state === 'renamed' ? r.labels.accountIds.length : 0), 0);
  const problems = outcome.results.filter((r): r is Exclude<FixResult, { status: 'applied' }> => r.status !== 'applied');
  const warned = outcome.results.filter((r) => r.status === 'applied' && r.warning);
  return (
    <div className={styles.stack} role="status">
      <p>
        <strong>{`${outcome.applied.toLocaleString('en-US')} applied, ${outcome.failed.toLocaleString('en-US')} failed, ${outcome.changed.toLocaleString('en-US')} changed since the preview${outcome.notAttempted > 0 ? `, ${outcome.notAttempted.toLocaleString('en-US')} not attempted` : ''}.`}</strong>
        {relabelled > 0 ? ` ${relabelled.toLocaleString('en-US')} corporate account ${relabelled === 1 ? 'label was' : 'labels were'} renamed with them.` : ''}
      </p>
      {unconfirmed.length > 0 && (
        <p className="state-error" role="alert">
          {`${unconfirmed.length === 1 ? 'A firm was renamed, but its corporate account label was not' : `${unconfirmed.length.toLocaleString('en-US')} firms were renamed, but their corporate account labels were not`}: the Treasury API did not report a label rename, so it is older than this page. Rename the label from the account's page. Firms: ${unconfirmed.map((r) => `#${r.firmId}`).join(', ')}.${outcome.notAttempted > 0 ? ' The remaining firms were left alone. Update the API before trying again.' : ''}`}
        </p>
      )}
      {problems.length > 0 && (
        <ul className={styles.fixList} tabIndex={0} aria-label="Firms not changed">
          {problems.map((r) => (
            <li key={r.firmId}>
              <span className="mono">{r.firmName}</span>
              <span className="dt-sub">{` #${r.firmId}. `}</span>
              {r.status === 'failed'
                ? `Failed: ${r.error}${r.httpStatus ? ` (HTTP ${r.httpStatus}${r.code ? `, ${r.code}` : ''})` : ''}`
                : r.message}
            </li>
          ))}
        </ul>
      )}
      {warned.length > 0 && (
        <p className="state-error" role="alert">
          {`The audit log could not record ${warned.length} of the changes: ${warned.map((r) => `#${r.firmId}`).join(', ')}. They were still made.`}
        </p>
      )}
    </div>
  );
}

/** What a control asks the dialog to do. */
interface FixRequest {
  selection: Selection;
  action: FixAction;
  title: string;
  description: string;
  /** A rename of one row lets staff edit the new name: its starting value. */
  editableName?: string | null | undefined;
}

const OpenFix = createContext<((request: FixRequest) => void) | null>(null);

/**
 * Holds the one fix dialog of Admin → Names and gives the controls below it a
 * way to open it. The dialog lives here, above the list, because applying a fix
 * refreshes the list at once: the fixed row and its button are gone by the time
 * the result arrives, and a dialog rendered inside the row would go with them.
 */
export function NameFixes({ children }: { children: ReactNode }) {
  const [request, setRequest] = useState<FixRequest | null>(null);
  const [name, setName] = useState('');
  const [preview, setPreview] = useState<PreviewResult | null>(null);
  const [outcome, setOutcome] = useState<ApplyResult | null>(null);
  const [confirmation, setConfirmation] = useState('');
  const [pending, start] = useTransition();

  const selectionOf = (r: FixRequest, typed: string): Selection =>
    r.editableName !== undefined && r.selection.kind === 'row' ? { ...r.selection, newName: typed.trim() || null } : r.selection;

  // A result is applied in a transition of its own: an update made after an
  // await is not part of the action, and would be on screen one render before
  // `pending` ends, with the dialog still saying it is working.
  function runPreview(r: FixRequest, typed: string) {
    setOutcome(null);
    setConfirmation('');
    setPreview(null);
    start(async () => {
      const result = await previewNameFixesAction(selectionOf(r, typed));
      start(() => setPreview(result));
    });
  }
  function open(r: FixRequest) {
    const initial = r.editableName ?? '';
    setRequest(r);
    setName(initial);
    runPreview(r, initial);
  }
  function apply() {
    if (!request || !preview?.ok) return;
    start(async () => {
      const result = await applyNameFixesAction({
        selection: selectionOf(request, name),
        expected: preview.plan.fixes.map((f) => ({ firmId: f.firmId, action: f.action, newName: f.newName })),
        confirmation,
      });
      start(() => setOutcome(result));
    });
  }

  const ready = preview?.ok === true && preview.plan.fixes.length > 0 && confirmation.trim() === preview.confirmation;
  const done = outcome?.ok === true;
  // While the changes are being made the dialog stays: closing it would not stop
  // them, and would lose the list of what was and was not changed.
  const applying = pending && preview !== null;
  const close = () => { if (!applying) setRequest(null); };
  return (
    <OpenFix.Provider value={open}>
      {children}
      {request && (
        <Dialog
          open
          onClose={close}
          title={request.title}
          description={done ? undefined : request.description}
          size="md"
          actions={<>
            <button type="button" className="btn" disabled={applying} onClick={close}>{done ? 'Close' : 'Cancel'}</button>
            {!done && <button type="button" className="btn btn-primary" disabled={pending || !ready} onClick={apply}>{applying ? 'Working…' : `${VERB[request.action]} ${preview?.ok ? preview.plan.fixes.length.toLocaleString('en-US') : ''}`.trim()}</button>}
          </>}
        >
          <div className={styles.stack}>
            {request.editableName !== undefined && !done && (
              <div className={styles.row}>
                <label className="field grow">
                  <span className="field-label">New name</span>
                  <input className="input mono" value={name} maxLength={64} onChange={(e) => { setName(e.target.value); setPreview(null); setConfirmation(''); }} />
                </label>
                <button type="button" className="btn" disabled={pending} onClick={() => runPreview(request, name)}>Check name</button>
              </div>
            )}
            {pending && !preview && <p role="status">Checking what would change…</p>}
            {preview && !preview.ok && <p role="alert" className="state-error">{preview.error}</p>}
            {preview?.ok && !done && <Plan preview={preview} />}
            {preview?.ok && !done && preview.plan.fixes.length > 0 && (
              <label className="field">
                <span className="field-label">{preview.single ? `Retype ${preview.confirmation} to confirm` : `Type ${preview.confirmation} to confirm`}</span>
                <input className="input" value={confirmation} autoComplete="off" onChange={(e) => setConfirmation(e.target.value)} />
              </label>
            )}
            {outcome && !outcome.ok && <p role="alert" className="state-error">{outcome.error}</p>}
            {outcome?.ok && <Outcome outcome={outcome} />}
          </div>
        </Dialog>
      )}
    </OpenFix.Provider>
  );
}

/** A button that opens the page's fix dialog. Disabled, with the reason beside it, when the fix is unavailable. */
function FixButton({ request, label, ariaLabel, disabledReason }: {
  request: FixRequest;
  label: string;
  ariaLabel: string;
  disabledReason: string | null;
}) {
  const open = useContext(OpenFix);
  return (
    <>
      <button type="button" className="btn btn-quiet" aria-label={ariaLabel} disabled={disabledReason !== null || !open} onClick={() => open?.(request)}>{label}</button>
      {disabledReason !== null && <span className="dt-sub">{` ${disabledReason}`}</span>}
    </>
  );
}

/** Rename or Release for one row. */
export function RowFix({ rowKey, action, firmName, suggestedName, disabledReason }: {
  rowKey: string;
  action: FixAction;
  firmName: string;
  suggestedName: string | null;
  disabledReason: string | null;
}) {
  const rename = action === 'rename-firm';
  return (
    <FixButton
      request={{
        selection: { kind: 'row', key: rowKey },
        action,
        title: rename ? `Rename ${firmName}` : `Release the name ${firmName}`,
        description: rename
          ? 'The firm gets the new name, and its corporate account label follows. Nothing changes until you confirm.'
          : 'The disbanded firm stops reserving its name, so the player or government account that holds it is the only one left. Nothing changes until you confirm.',
        editableName: rename ? suggestedName ?? '' : undefined,
      }}
      label={VERB[action]}
      ariaLabel={`${VERB[action]} ${firmName}`}
      disabledReason={disabledReason}
    />
  );
}

/** Rename or Release for every row that matches the current filters. */
export function BulkFix({ action, count, query, disabledReason }: {
  action: FixAction;
  count: number;
  query: string;
  disabledReason: string | null;
}) {
  const rename = action === 'rename-firm';
  const noun = rename ? (count === 1 ? 'firm' : 'firms') : (count === 1 ? 'name' : 'names');
  return (
    <FixButton
      request={{
        selection: { kind: 'bulk', action, query },
        action,
        title: rename ? 'Rename the firms in this list' : 'Release the names in this list',
        description: 'This covers every row that matches the search and filters now. Review the preview before confirming.',
      }}
      label={`${VERB[action]} ${count.toLocaleString('en-US')} ${noun}`}
      ariaLabel={`${VERB[action]} ${count.toLocaleString('en-US')} ${noun} matching the current filters`}
      disabledReason={disabledReason}
    />
  );
}
