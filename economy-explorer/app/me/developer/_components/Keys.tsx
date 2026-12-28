'use client';
import { useState } from 'react';
import { ConfirmButton } from '@/components/developerApps/ConfirmButton';
import { Feedback } from '@/components/developerApps/Feedback';
import { ShownOnce } from '@/components/developerApps/ShownOnce';
import { useAction } from '@/components/developerApps/useAction';
import { issueKeyAction, labelKeyAction, reissueKeyAction, revokeKeyAction } from '@/lib/actions/playerKeys';

export interface KeyFirm { firmId: number; name: string; accounts: { accountId: number; label: string }[] }

export function IssueKeyForm({ hasPersonal, firms }: { hasPersonal: boolean; firms: KeyFirm[] }) {
  const { pending, error, note, run } = useAction();
  const [scope, setScope] = useState(hasPersonal ? 'personal' : firms[0] ? String(firms[0].firmId) : '');
  const [account, setAccount] = useState('');
  const [label, setLabel] = useState('');
  const [token, setToken] = useState<string | null>(null);
  const firm = firms.find((f) => String(f.firmId) === scope);

  if (!hasPersonal && firms.length === 0) return <p className="me-empty">You have no account to issue a key for.</p>;
  return <div className="da-stack">
    <form className="da-row" onSubmit={(e) => {
      e.preventDefault();
      setToken(null);
      run(() => issueKeyAction(firm
        ? { type: 'BUSINESS', firmId: firm.firmId, ...(account && { accountId: Number(account) }), label }
        : { type: 'PERSONAL', label }), (r) => { setToken(r.token ?? null); setLabel(''); });
    }}>
      <label className="field"><span className="field-label">Key for</span>
        <select className="select" value={scope} onChange={(e) => { setScope(e.target.value); setAccount(''); }}>
          {hasPersonal && <option value="personal">My personal account</option>}
          {firms.map((f) => <option key={f.firmId} value={f.firmId}>Firm: {f.name}</option>)}
        </select>
      </label>
      {firm && <label className="field"><span className="field-label">Accounts</span>
        <select className="select" value={account} onChange={(e) => setAccount(e.target.value)}>
          <option value="">Whole firm</option>
          {firm.accounts.map((a) => <option key={a.accountId} value={a.accountId}>{a.label}</option>)}
        </select>
      </label>}
      <label className="field"><span className="field-label">Name (optional)</span>
        <input className="input" value={label} maxLength={64} onChange={(e) => setLabel(e.target.value)} />
      </label>
      <button type="submit" className="btn btn-primary" disabled={pending}>{pending ? 'Issuing…' : 'Issue key'}</button>
    </form>
    <Feedback error={error} note={note} />
    {token && <ShownOnce title="Your new API key" value={token} onDismiss={() => setToken(null)} />}
  </div>;
}

export function KeyActions({ keyId, label, revoked }: { keyId: number; label: string; revoked: boolean }) {
  const { pending, error, note, run } = useAction();
  const [token, setToken] = useState<string | null>(null);
  const [name, setName] = useState<string | null>(null);

  return <div className="da-stack">
    {name === null ? <div className="da-actions">
      <button type="button" className="btn" disabled={pending} onClick={() => setName(label)} aria-label={`Rename key ${keyId}`}>Rename</button>
      {!revoked && <>
        <ConfirmButton disabled={pending} label={`Reissue key ${keyId}`}
          confirm={`Reissue key #${keyId}? Its current token stops working at once.`}
          onConfirm={() => run(() => reissueKeyAction(keyId), (r) => setToken(r.token ?? null))}>Reissue</ConfirmButton>
        <ConfirmButton disabled={pending} label={`Revoke key ${keyId}`}
          confirm={`Revoke key #${keyId}? This cannot be undone.`}
          onConfirm={() => run(() => revokeKeyAction(keyId))}>Revoke</ConfirmButton>
      </>}
    </div> : <form className="da-row" onSubmit={(e) => { e.preventDefault(); run(() => labelKeyAction(keyId, name), () => setName(null)); }}>
      <label className="field"><span className="sr-only">Name for key {keyId}</span>
        <input className="input" value={name} maxLength={64} autoFocus onChange={(e) => setName(e.target.value)} />
      </label>
      <button type="submit" className="btn" disabled={pending}>Save</button>
      <button type="button" className="btn btn-quiet" onClick={() => setName(null)}>Cancel</button>
    </form>}
    <Feedback error={error} note={note} />
    {token && <ShownOnce title={`New token for key #${keyId}`} value={token} onDismiss={() => setToken(null)} />}
  </div>;
}
