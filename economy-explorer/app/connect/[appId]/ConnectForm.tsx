'use client';
import { useState, useTransition } from 'react';
import { CopyButton } from '@/components/entity/CopyButton';
import { ActionNote } from '@/components/admin/ActionNote';
import { decideConnectAction, type ConnectOutcome } from '@/lib/actions/connect';

type Done = Extract<ConnectOutcome, { ok: true }>;

export function ConnectForm({ appId, appName, versionId, customer, customerRef, accounts, spends }: {
  appId: string; appName: string; versionId: number; customer: boolean; customerRef?: string | undefined; spends: boolean;
  accounts: { accountId: number; label: string }[];
}) {
  const [pending, start] = useTransition();
  const [error, setError] = useState<string | null>(null);
  const [done, setDone] = useState<Done | null>(null);
  const [account, setAccount] = useState(String(accounts[0]?.accountId ?? ''));
  const [payment, setPayment] = useState('');
  const [daily, setDaily] = useState('');
  const [days, setDays] = useState('');

  const decide = (decision: 'approve' | 'decline') => {
    setError(null);
    start(async () => {
      try {
        const result = await decideConnectAction({
          appId, versionId, customer, ...(customerRef !== undefined && { customerRef }), decision, accountId: Number(account),
          ...(spends && { paymentLimit: payment, dailyLimit: daily }),
          expiresInDays: days ? Number(days) : null,
        });
        if (!result.ok) return setError(result.error);
        setDone(result);
        // A spending grant stays here: the customer still has to confirm in game.
        if (result.redirectTo && result.status !== 'pending') window.location.assign(result.redirectTo);
      } catch {
        setError('That did not work. Reload the page and try again.');
      }
    });
  };

  if (done) {
    const command = `/treasuryapi apps confirm ${done.grantId}`;
    return <div className="da-card" role="status">
      {done.status === 'pending' ? <>
        <h2>One more step: confirm in game</h2>
        <p>{appName} cannot do anything yet. Join the server and run:</p>
        <code className="da-value">{command}</code>
        <div className="da-actions"><CopyButton value={command} label="Copy command" className="btn" /></div>
        <p className="da-hint">The request expires after 24 hours. To refuse it, run /treasuryapi apps decline {done.grantId}.</p>
      </> : done.status === 'approved' ? <>
        <h2>Connected</h2>
        <p>{appName} now has access. You can remove it at any time under Connected apps.</p>
      </> : <>
        <h2>Declined</h2>
        <p>{appName} has no access.</p>
      </>}
      <ActionNote note={done.note ?? null} />
      <div className="da-actions">
        {done.redirectTo && <a className="btn btn-primary" href={done.redirectTo} rel="noreferrer">Return to the app</a>}
        <a className="btn" href="/me/apps">Connected apps</a>
      </div>
    </div>;
  }

  return <form className="da-form" onSubmit={(e) => { e.preventDefault(); decide('approve'); }}>
    <label className="field"><span className="field-label">Account to connect</span>
      <select className="select" value={account} required onChange={(e) => setAccount(e.target.value)}>
        {accounts.map((a) => <option key={a.accountId} value={a.accountId}>{a.label}</option>)}
      </select>
    </label>
    {spends && <fieldset className="da-fieldset">
      <legend className="field-label">Spending limits</legend>
      <div className="da-row">
        <label className="field"><span className="field-label">Most per payment</span>
          <input className="input" inputMode="decimal" value={payment} required pattern="\d+(\.\d{1,2})?" onChange={(e) => setPayment(e.target.value)} />
        </label>
        <label className="field"><span className="field-label">Most per day</span>
          <input className="input" inputMode="decimal" value={daily} required pattern="\d+(\.\d{1,2})?" onChange={(e) => setDaily(e.target.value)} />
        </label>
      </div>
      <p className="da-hint">You can lower these later. Raising them means connecting again.</p>
    </fieldset>}
    <label className="field"><span className="field-label">Access ends</span>
      <select className="select" value={days} onChange={(e) => setDays(e.target.value)}>
        <option value="">When I remove it</option>
        <option value="30">After 30 days</option>
        <option value="90">After 90 days</option>
        <option value="365">After a year</option>
      </select>
    </label>
    {error && <p className="state-error" role="alert">{error}</p>}
    <div className="da-actions">
      <button type="submit" className="btn btn-primary" disabled={pending}>{pending ? 'Sending…' : 'Approve'}</button>
      {/* Declining needs no limits, so it skips the form's validation. */}
      <button type="button" className="btn" disabled={pending} onClick={() => decide('decline')}>Decline</button>
    </div>
  </form>;
}
