'use client';

import { useId, useState, useTransition } from 'react';
import { useRouter } from 'next/navigation';
import { Dialog } from '@democracycraft/design-system/popover';
import { retirePlayerNameAction } from '@/lib/actions/admin-names';
import { useRefocusAfterRefusal } from '../_components/useRefocusAfterRefusal';
import styles from '../admin.module.css';

/**
 * The Retire player name control of a linked government and player row on Admin →
 * Names (PAR-501). The player's UUID already redirects to the account; retiring
 * the name takes it away from the player. The dialog asks staff to type the name.
 * Only the row key and that text go to the server, which finds the player, the
 * account and the name for itself.
 */
export function RetireName({ rowKey, name, accountId }: { rowKey: string; name: string; accountId: number }) {
  const router = useRouter();
  const inputId = useId();
  const [open, setOpen] = useState(false);
  const [typed, setTyped] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [warning, setWarning] = useState<string | null>(null);
  const [pending, start] = useTransition();
  const confirmRef = useRefocusAfterRefusal(error);

  const matches = typed.trim() === name;
  // A request in flight keeps the dialog open, so its outcome is always shown.
  const close = () => {
    if (pending) return;
    setOpen(false);
    // A warning means the name is already retired and the row is out of date.
    if (warning) router.refresh();
  };
  const show = () => { setTyped(''); setError(null); setWarning(null); setOpen(true); };
  // The refusal is cleared before the transition starts, and the outcome applied in a
  // transition of its own, as in the account redirect dialogs.
  const retire = () => {
    setError(null);
    start(async () => {
      const r = await retirePlayerNameAction({ key: rowKey, confirmation: typed });
      start(() => {
        if (!r.ok) { setError(r.error); return; }
        if (r.warning) { setWarning(r.warning); return; }
        setOpen(false);
        router.refresh();
      });
    });
  };

  const done = warning !== null;
  return <>
    <button type="button" className="btn btn-quiet" aria-label={`Retire player name ${name}`} onClick={show}>Retire player name</button>
    <Dialog open={open} onClose={close} title={`Retire the player name ${name}`} size="md"
      description={done ? undefined : `${name} is both a player and government account #${accountId}. The player's UUID already redirects to that account.`}
      actions={done
        ? <button type="button" className="btn btn-primary" onClick={close}>Close</button>
        : <>
          <button type="button" className="btn btn-quiet" disabled={pending} onClick={close}>Cancel</button>
          <button ref={confirmRef} type="button" className="btn btn-primary" disabled={pending || !matches} onClick={(e) => { if (e.detail <= 1) retire(); }}>{pending ? 'Retiring…' : 'Retire name'}</button>
        </>}>
      <div className={`${styles.stack} ${styles.dialogContent}`}>
        {done
          ? <p role="alert" className="state-error">{warning}</p>
          : <>
            <p>{`Retiring the name takes it away from the player, so only the government account holds it. The player's record, wallet and history are kept, and payments other plugins make to that UUID keep going to account #${accountId}.`}</p>
            <p>Until the name namespace is enforced, that Minecraft account takes the name back if it joins the server again, and this row returns.</p>
            <label className="field" htmlFor={inputId}>
              <span className="field-label">{`Type ${name} to confirm`}</span>
              <input id={inputId} className="input" value={typed} autoComplete="off" disabled={pending} onChange={(e) => setTyped(e.target.value)} />
            </label>
            {error && <p role="alert" className="state-error">{error}</p>}
          </>}
      </div>
    </Dialog>
  </>;
}
