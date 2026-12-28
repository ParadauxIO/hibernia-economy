'use client';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { useState } from 'react';
import { ConfirmButton } from '@/components/developerApps/ConfirmButton';
import { Feedback } from '@/components/developerApps/Feedback';
import { ShownOnce } from '@/components/developerApps/ShownOnce';
import { useAction } from '@/components/developerApps/useAction';
import {
  addAddressAction, addDomainAction, createCredentialAction, deleteAppAction, deleteAppWebhookAction,
  removeAddressAction, revokeCredentialAction, rotateAppSecretAction, saveAppWebhookAction, submitAppAction,
  testAppWebhookAction, verifyDomainAction,
} from '@/lib/actions/developerApps';

export function SubmitForReview({ appId }: { appId: string }) {
  const { pending, error, note, run } = useAction();
  const [accepted, setAccepted] = useState(false);
  return <form className="da-form" onSubmit={(e) => { e.preventDefault(); run(() => submitAppAction(appId, accepted)); }}>
    <label className="da-check">
      <input type="checkbox" checked={accepted} required onChange={(e) => setAccepted(e.target.checked)} />
      <span>I accept the <Link href="/me/developer/apps/terms" target="_blank" prefetch={false}>developer terms</Link>.</span>
    </label>
    <Feedback error={error} note={note} />
    <div className="da-actions"><button type="submit" className="btn btn-primary" disabled={pending}>{pending ? 'Submitting…' : 'Submit for review'}</button></div>
  </form>;
}

export function NewCredential({ appId, full }: { appId: string; full: boolean }) {
  const { pending, error, note, run } = useAction();
  const [token, setToken] = useState<string | null>(null);
  return <div className="da-stack">
    <div className="da-actions">
      <button type="button" className="btn" disabled={pending || full}
        onClick={() => run(() => createCredentialAction(appId), (r) => setToken(r.token ?? null))}>New credential</button>
      {full && <span className="da-hint">You have two live credentials. Revoke one first.</span>}
    </div>
    <Feedback error={error} note={note} />
    {token && <ShownOnce title="Your new app credential" value={token} onDismiss={() => setToken(null)} />}
  </div>;
}

/** A row's remove or revoke button. */
function RowRemove({ question, label, text, action }: { question: string; label: string; text: string; action: () => ReturnType<typeof deleteAppAction> }) {
  const { pending, error, note, run } = useAction();
  return <span className="da-actions">
    <ConfirmButton disabled={pending} label={label} confirm={question} onConfirm={() => run(action)}>{text}</ConfirmButton>
    <Feedback error={error} note={note} />
  </span>;
}

export function RevokeCredential({ appId, credentialId }: { appId: string; credentialId: number }) {
  return <RowRemove text="Revoke" label={`Revoke credential ${credentialId}`}
    question={`Revoke credential #${credentialId}? Anything still using it stops working at once.`}
    action={() => revokeCredentialAction(appId, credentialId)} />;
}

export function RemoveAddress({ appId, addressId, cidr }: { appId: string; addressId: number; cidr: string }) {
  return <RowRemove text="Remove" label={`Remove ${cidr}`} question={`Remove ${cidr}? Payments from it will be refused.`}
    action={() => removeAddressAction(appId, addressId)} />;
}

export function AddAddress({ appId }: { appId: string }) {
  const { pending, error, note, run } = useAction();
  const [cidr, setCidr] = useState('');
  const [label, setLabel] = useState('');
  return <div className="da-stack">
    <form className="da-row" onSubmit={(e) => {
      e.preventDefault();
      run(() => addAddressAction(appId, cidr, label), () => { setCidr(''); setLabel(''); });
    }}>
      <label className="field"><span className="field-label">IP address or range</span>
        <input className="input" value={cidr} required placeholder="203.0.113.10" onChange={(e) => setCidr(e.target.value)} />
      </label>
      <label className="field"><span className="field-label">Name (optional)</span>
        <input className="input" value={label} maxLength={64} onChange={(e) => setLabel(e.target.value)} />
      </label>
      <button type="submit" className="btn" disabled={pending}>Add address</button>
    </form>
    <Feedback error={error} note={note} />
  </div>;
}

export function AddDomain({ appId }: { appId: string }) {
  const { pending, error, note, run } = useAction();
  const [host, setHost] = useState('');
  return <div className="da-stack">
    <form className="da-row" onSubmit={(e) => { e.preventDefault(); run(() => addDomainAction(appId, host), () => setHost('')); }}>
      <label className="field"><span className="field-label">Domain</span>
        <input className="input" value={host} required placeholder="shop.example.com" onChange={(e) => setHost(e.target.value)} />
      </label>
      <button type="submit" className="btn" disabled={pending}>Add domain</button>
    </form>
    <Feedback error={error} note={note} />
  </div>;
}

export function VerifyDomain({ appId, host }: { appId: string; host: string }) {
  const { pending, error, note, run } = useAction();
  const [missing, setMissing] = useState(false);
  return <span className="da-actions">
    <button type="button" className="btn" disabled={pending} aria-label={`Verify ${host}`}
      onClick={() => { setMissing(false); run(() => verifyDomainAction(appId, host), (r) => setMissing(!r.verified)); }}>
      {pending ? 'Checking…' : 'Verify'}
    </button>
    {missing && <span role="alert" className="da-hint">The code was not found. Check the file and try again.</span>}
    <Feedback error={error} note={note} />
  </span>;
}

export function WebhookSettings({ appId, webhook }: { appId: string; webhook: { targetUrl: string; active: boolean } | null }) {
  const { pending, error, note, run } = useAction();
  const [url, setUrl] = useState(webhook?.targetUrl ?? '');
  const [active, setActive] = useState(webhook?.active ?? true);
  const [secret, setSecret] = useState<string | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const perform = (action: () => ReturnType<typeof deleteAppAction>, done: string, then?: () => void) => {
    setMessage(null);
    run(action, (r) => { if (r.token) setSecret(r.token); setMessage(done); then?.(); });
  };
  return <div className="da-stack">
    <form className="da-form" onSubmit={(e) => { e.preventDefault(); perform(() => saveAppWebhookAction(appId, url, active), 'Webhook saved.'); }}>
      <label className="field"><span className="field-label">Webhook URL</span>
        <input className="input" type="url" value={url} required maxLength={2048} placeholder="https://example.com/hooks" onChange={(e) => setUrl(e.target.value)} />
      </label>
      <label className="da-check"><input type="checkbox" checked={active} onChange={(e) => setActive(e.target.checked)} /><span>Send events</span></label>
      <div className="da-actions">
        <button type="submit" className="btn" disabled={pending}>Save webhook</button>
        {webhook && <>
          <button type="button" className="btn" disabled={pending} onClick={() => perform(() => testAppWebhookAction(appId), 'Test event queued.')}>Send test</button>
          <ConfirmButton disabled={pending} confirm="Make a new signing secret? The old one stops working at once."
            onConfirm={() => perform(() => rotateAppSecretAction(appId), 'New secret made.')}>New secret</ConfirmButton>
          <ConfirmButton disabled={pending} label="Delete webhook" confirm="Delete the webhook? No more events will be sent."
            onConfirm={() => perform(() => deleteAppWebhookAction(appId), 'Webhook deleted.', () => { setUrl(''); setActive(true); setSecret(null); })}>Delete</ConfirmButton>
        </>}
      </div>
    </form>
    {message && !error && <p role="status" className="da-hint">{message}</p>}
    <Feedback error={error} note={note} />
    {secret && <ShownOnce title="Webhook signing secret" value={secret} onDismiss={() => setSecret(null)}>
      <span className="da-hint">Each delivery carries X-Treasury-Signature, an HMAC-SHA256 of the body made with this secret.</span>
    </ShownOnce>}
  </div>;
}

export function DeleteApp({ appId, name }: { appId: string; name: string }) {
  const router = useRouter();
  const { pending, error, note, run } = useAction();
  return <div className="da-stack">
    <div className="da-actions">
      <ConfirmButton disabled={pending} confirm={`Delete ${name}? All customer access and credentials end. This cannot be undone.`}
        onConfirm={() => run(() => deleteAppAction(appId), () => router.push('/me/developer/apps'))}>Delete app</ConfirmButton>
    </div>
    <Feedback error={error} note={note} />
  </div>;
}
