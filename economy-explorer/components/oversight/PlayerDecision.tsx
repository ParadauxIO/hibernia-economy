'use client';

import { useActionState } from 'react';
import { playerPayment } from '@/lib/actions/playerPayments';
import styles from './oversight.module.css';

export function PlayerDecision({ id }: { id: string }) {
  const [error, submit, pending] = useActionState(playerPayment.bind(null, id), '');
  return <form className={styles.form} action={submit}>
    <button className="btn" disabled={pending} name="action" value="approve">Approve direct debit</button>
    <button className="btn btn-quiet" disabled={pending} name="action" value="decline">Decline</button>
    {error && <span role="alert">{error}</span>}
  </form>;
}
