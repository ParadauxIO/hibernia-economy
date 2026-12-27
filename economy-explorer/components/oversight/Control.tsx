'use client';
import { useState, useTransition } from 'react';
import { useRouter } from 'next/navigation';
import { saveOversight } from '@/lib/actions/oversight';
import { ActionNote } from '@/components/admin/ActionNote';
import styles from './oversight.module.css';

type Props = { id: string } & ({ type: 'mandate'; expected: string } |
  { type: 'limits'; revision: number; payment: string; daily: string });

export function Control(props: Props) {
  const [busy, start] = useTransition();
  const [result, setResult] = useState('');
  const [note, setNote] = useState<string | null>(null);
  const router = useRouter();
  return <form className={styles.form} onSubmit={e => {
    e.preventDefault();
    const form = e.currentTarget;
    const values = Object.fromEntries(new FormData(form));
    if (values.next === 'CANCELLED' && !window.confirm('Permanently cancel agreement #' + props.id + '? Payments in progress can still finish.')) return;
    setResult('');
    setNote(null);
    start(async () => {
      const response = await saveOversight({ ...props, ...values });
      setResult(response.error ?? 'Saved.');
      setNote('note' in response ? response.note ?? null : null);
      if (!response.error) {
        form.reset();
        router.refresh();
      }
    });
  }}>
    {props.type === 'limits' ? <>
      <label>Per payment<input name="payment" defaultValue={props.payment} inputMode="decimal" placeholder="Unlimited" /></label>
      <label>Per UTC day<input name="daily" defaultValue={props.daily} inputMode="decimal" placeholder="Unlimited" /></label>
    </> : <label>Action<select name="next" defaultValue="" required>
      <option value="" disabled>Choose action</option>
      {props.expected === 'ACTIVE' && <option value="HELD">Place on hold</option>}
      {props.expected === 'HELD' && <option value="ACTIVE">Release hold</option>}
      <option value="CANCELLED">Cancel permanently</option>
    </select></label>}
    <label>Reason<input name="reason" maxLength={255} required placeholder="Required for audit" /></label>
    <button className="btn" type="submit" disabled={busy}>{busy ? 'Saving…' : 'Save change'}</button>
    <span role="status">{result}</span>
    <ActionNote note={note} />
  </form>;
}
