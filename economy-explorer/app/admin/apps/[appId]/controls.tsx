'use client';

import { useState, useTransition } from 'react';
import { useRouter } from 'next/navigation';
import { ActionNote } from '@/components/admin/ActionNote';
import {
  clearAddressExemptionAction, decideAppVersionAction, resumeAppAction, setAddressExemptionAction, suspendAppAction,
} from '@/lib/actions/admin-apps';
import type { ReviewDecision } from '@/lib/treasuryApps';
import styles from '../../admin.module.css';

type Result = { ok: boolean; error?: string; note?: string };

function useSubmit() {
  const router = useRouter();
  const [pending, start] = useTransition();
  const [error, setError] = useState<string | null>(null);
  const [note, setNote] = useState<string | null>(null);
  const run = (change: () => Promise<Result>, done: () => void) => {
    setError(null);
    setNote(null);
    start(async () => {
      try {
        const result = await change();
        if (!result.ok) return setError(result.error ?? 'The change was not made.');
        setNote(result.note ?? null);
        done();
        router.refresh();
      } catch {
        setError('The change was not made. Reload the page and try again.');
      }
    });
  };
  return { pending, error, note, run };
}

export function DecisionForm({ appId, versionId }: { appId: string; versionId: number }) {
  const [text, setText] = useState('');
  const { pending, error, note, run } = useSubmit();
  const decide = (decision: ReviewDecision) => run(() => decideAppVersionAction(appId, versionId, decision, text), () => setText(''));
  const blank = !text.trim();
  return (
    <div className={styles.stack}>
      <label className="field">
        <span className="field-label">Note to the developer</span>
        <textarea className="input" rows={3} maxLength={1000} value={text} onChange={(e) => setText(e.target.value)} aria-describedby="decision-hint" />
      </label>
      <p id="decision-hint" className={styles.hint}>The developer sees this note. It is required to reject or request changes.</p>
      <div className={styles.row}>
        <button type="button" className="btn btn-primary" disabled={pending} onClick={() => decide('APPROVE')}>Approve</button>
        <button type="button" className="btn" disabled={pending || blank} onClick={() => decide('REQUEST_CHANGES')}>Request changes</button>
        <button type="button" className={`btn ${styles.danger}`} disabled={pending || blank} onClick={() => decide('REJECT')}>Reject</button>
      </div>
      {error && <p role="alert" className="state-error small">{error}</p>}
      <ActionNote note={note} />
    </div>
  );
}

/** One change that needs a reason. */
function ReasonForm({ label, button, danger, change }: {
  label: string;
  button: string;
  danger?: boolean;
  change: (reason: string) => Promise<Result>;
}) {
  const [reason, setReason] = useState('');
  const { pending, error, note, run } = useSubmit();
  return (
    <form className={styles.stack} onSubmit={(e) => { e.preventDefault(); run(() => change(reason), () => setReason('')); }}>
      <div className={styles.row}>
        <label className={`field ${styles.grow}`}>
          <span className="field-label">{label}</span>
          <input className="input" value={reason} maxLength={500} required autoComplete="off" onChange={(e) => setReason(e.target.value)} />
        </label>
        <button type="submit" className={`btn ${danger ? styles.danger : 'btn-primary'}`} disabled={pending || !reason.trim()}>{button}</button>
      </div>
      {error && <p role="alert" className="state-error small">{error}</p>}
      <ActionNote note={note} />
    </form>
  );
}

export function SuspensionForm({ appId, suspended }: { appId: string; suspended: boolean }) {
  return suspended
    ? <ReasonForm key="resume" label="Reason for resuming" button="Resume app" change={(r) => resumeAppAction(appId, r)} />
    : <ReasonForm key="suspend" label="Reason for suspending" button="Suspend app" danger change={(r) => suspendAppAction(appId, r)} />;
}

export function ExemptionForm({ appId, exempt }: { appId: string; exempt: boolean }) {
  return exempt
    ? <ReasonForm key="clear" label="Reason for removing the exemption" button="Remove exemption" change={(r) => clearAddressExemptionAction(appId, r)} />
    : <ReasonForm key="set" label="Reason for the exemption" button="Exempt from address rule" danger change={(r) => setAddressExemptionAction(appId, r)} />;
}
