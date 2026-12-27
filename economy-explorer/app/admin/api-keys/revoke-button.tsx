'use client';
import { useTransition, useState } from 'react';
import { useRouter } from 'next/navigation';
import { revokeApiKeyAction } from '@/lib/actions/admin';
import { ActionNote } from '@/components/admin/ActionNote';

export function RevokeButton({ keyId }: { keyId: number }) {
  const router = useRouter();
  const [pending, start] = useTransition();
  const [err, setErr] = useState<string | null>(null);
  const [note, setNote] = useState<string | null>(null);

  function onClick() {
    if (!confirm(`Revoke API key #${keyId}? Cannot be undone.`)) return;
    start(async () => {
      setNote(null);
      const r = await revokeApiKeyAction(keyId);
      if (!r.ok) setErr(r.error ?? 'Failed');
      else { setNote(r.note ?? null); router.refresh(); }
    });
  }

  return (
    <>
      <button type="button" className="btn btn-quiet" disabled={pending} onClick={onClick} aria-label={`Revoke key ${keyId}`}>
        {pending ? 'Revoking…' : 'Revoke'}
      </button>
      {err && <span role="alert" className="state-error small">{err}</span>}
      <ActionNote note={note} />
    </>
  );
}
