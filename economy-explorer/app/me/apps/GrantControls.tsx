'use client';
import { useState } from 'react';
import { ConfirmButton } from '@/components/developerApps/ConfirmButton';
import { Feedback } from '@/components/developerApps/Feedback';
import { useAction } from '@/components/developerApps/useAction';
import { lowerLimitsAction, revokeGrantAction } from '@/lib/actions/appGrants';

export function GrantControls({ grantId, name, limits }: {
  grantId: string; name: string; limits: { payment: string; daily: string } | null;
}) {
  const { pending, error, note, run } = useAction();
  const [edit, setEdit] = useState<{ payment: string; daily: string } | null>(null);
  return <div className="da-stack">
    <div className="da-actions">
      {limits && !edit && <button type="button" className="btn" onClick={() => setEdit(limits)}>Lower limits</button>}
      <ConfirmButton disabled={pending} label={`Remove access for ${name}`} confirm={`Remove ${name}’s access? It stops at once.`}
        onConfirm={() => run(() => revokeGrantAction(grantId))}>Remove access</ConfirmButton>
    </div>
    {edit && limits && <form className="da-row" onSubmit={(e) => {
      e.preventDefault();
      run(() => lowerLimitsAction(grantId, edit.payment, edit.daily), () => setEdit(null));
    }}>
      <label className="field"><span className="field-label">Most per payment</span>
        <input className="input" inputMode="decimal" required pattern="\d+(\.\d{1,2})?" value={edit.payment} onChange={(e) => setEdit({ ...edit, payment: e.target.value })} />
      </label>
      <label className="field"><span className="field-label">Most per day</span>
        <input className="input" inputMode="decimal" required pattern="\d+(\.\d{1,2})?" value={edit.daily} onChange={(e) => setEdit({ ...edit, daily: e.target.value })} />
      </label>
      <button type="submit" className="btn btn-primary" disabled={pending}>Save limits</button>
      <button type="button" className="btn btn-quiet" onClick={() => setEdit(null)}>Cancel</button>
    </form>}
    <Feedback error={error} note={note} />
  </div>;
}
