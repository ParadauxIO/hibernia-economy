'use client';

import { useId, useLayoutEffect, useRef, useState, useTransition, type ReactNode, type RefObject } from 'react';
import { flushSync } from 'react-dom';
import { useRouter } from 'next/navigation';
import { DescriptionList, Tag, When } from '@democracycraft/design-system';
import { Dialog } from '@democracycraft/design-system/popover';
import { removeAccountRedirectAction, reviewAccountRedirectAction, saveAccountRedirectAction } from '@/lib/actions/accountRedirects';
import type { RedirectReview } from '@/lib/services/accountRedirects';
import styles from '../admin.module.css';

export interface RedirectTarget { accountId: number; label: string }
export interface RedirectPlayer { uuid: string; name: string | null }
export interface StoredRedirect { accountId: number; accountLabel: string; note: string | null }

const NOTE_MAX = 255; // account_redirects.note VARCHAR(255)
const WHO_MAX = 64; // a dashed UUID is 36 characters; leave room for pasted spaces, which the server trims
const APPLIES = 'Game servers apply the change within about 30 seconds.';

const playerLabel = (p: RedirectPlayer) => p.name ?? p.uuid;
const accountLabel = (name: string | null, id: number) => `${name ?? 'Unnamed account'} (#${id})`;

/**
 * A button is disabled while its request runs, and Chrome then drops keyboard
 * focus to the page. When the request is refused, focus returns to the button.
 * This is a layout effect so that focus is back in the same commit that shows
 * the refusal. A passive effect runs a moment later, and until then the refusal
 * is on screen with focus still on the page.
 */
function useRefocusAfterRefusal(error: string | null) {
  const button = useRef<HTMLButtonElement>(null);
  useLayoutEffect(() => { if (error && document.activeElement === document.body) button.current?.focus(); }, [error]);
  return button;
}

/** What the server resolved, and what saving it will do. Focusable, so the dialog can move focus to it. */
function Review({ review, note, ref }: { review: RedirectReview; note: string | null; ref: RefObject<HTMLDivElement | null> }) {
  const target = accountLabel(review.target.name, review.target.accountId);
  const sameTarget = review.current?.accountId === review.target.accountId;
  return <div ref={ref} tabIndex={-1} role="group" aria-label="Review" className={styles.stack}>
    <DescriptionList items={[
      { label: 'Minecraft account', value: <>{review.player.name ?? <span className="muted">No name on record</span>}<br /><span className="mono">{review.player.uuid}</span></> },
      ...(review.player.lastSeen ? [{ label: 'Last seen', value: <When value={review.player.lastSeen} /> }] : []),
      ...(review.current && !sameTarget ? [{ label: 'Pays into now', value: accountLabel(review.current.accountName, review.current.accountId) }] : []),
      { label: sameTarget ? 'Pays into' : 'Will pay into', value: target },
      { label: 'Note', value: note ?? <span className="muted">None</span> },
    ]} />
    {!review.player.known && <p className={styles.hint}><Tag tone="warn">Never seen</Tag> No player with this UUID has joined this economy. Check it is the UUID the plugin pays before you save.</p>}
    {sameTarget
      ? <p className={styles.hint}>Only the note changes.</p>
      : <p className={styles.hint}>Whoever controls this Minecraft account will be able to spend from {target} through any plugin that pays with Vault, such as shops and pay commands.</p>}
    {!review.current && review.wallet && <p className={styles.hint}>
      Vault stops using their personal wallet #{review.wallet.accountId}{review.wallet.balance !== null && <>, which holds {review.wallet.balance}</>}. The money stays there until someone moves it.
    </p>}
    {!sameTarget && <p className={styles.hint}>{APPLIES}</p>}
  </div>;
}

/**
 * Adds a redirect or changes a stored one in two steps: the form, then a
 * review of the player and account the server resolved. Without `player` the
 * admin types a name or UUID; with `player` it is fixed; with `current` this
 * changes the stored redirect.
 */
export function SaveRedirectButton({ targets, player, current, suggestedAccountId }: {
  targets: readonly RedirectTarget[];
  player?: RedirectPlayer;
  current?: StoredRedirect;
  suggestedAccountId?: number;
}) {
  const router = useRouter();
  const id = useId();
  const [open, setOpen] = useState(false);
  const [pending, start] = useTransition();
  const [error, setError] = useState<string | null>(null);
  const [who, setWho] = useState('');
  const [target, setTarget] = useState('');
  const [note, setNote] = useState('');
  const [review, setReview] = useState<RedirectReview | null>(null);
  const formRef = useRef<HTMLFormElement>(null);
  const reviewRef = useRef<HTMLDivElement>(null);
  const primaryRef = useRefocusAfterRefusal(error);

  // The review takes the form's place: keyboard and screen reader users start at
  // its top, and focus never passes from Review to the button that confirms.
  useLayoutEffect(() => { if (review) reviewRef.current?.focus(); }, [review]);
  // Back puts the form where the review was, so focus goes to its first field, as when the dialog opens.
  const back = () => {
    flushSync(() => { setReview(null); setError(null); });
    formRef.current?.querySelector<HTMLElement>('input, select')?.focus();
  };

  // An archived target is no longer offered, but the redirect that uses it still has to show it.
  const options = current && !targets.some((t) => t.accountId === current.accountId)
    ? [{ accountId: current.accountId, label: `${current.accountLabel} (archived)` }, ...targets]
    : targets;
  const cleanNote = note.trim() || null;
  const unchanged = current !== undefined && Number(target) === current.accountId && cleanNote === (current.note?.trim() || null);
  const expectedAccountId = current?.accountId ?? null;

  // A request in flight keeps the dialog open, so its outcome is always shown.
  const close = () => { if (!pending) setOpen(false); };
  const show = () => {
    setWho('');
    setTarget(String(current?.accountId ?? suggestedAccountId ?? ''));
    setNote(current?.note ?? '');
    setReview(null);
    setError(null);
    setOpen(true);
  };
  // The last refusal is cleared before the transition starts: React holds updates
  // made inside a pending action until it settles, which would leave it on screen.
  // The outcome is applied in a transition of its own (updates after an await are
  // not part of the action), so it appears together with the end of `pending`.
  const askReview = () => {
    setError(null);
    start(async () => {
      const r = await reviewAccountRedirectAction({ player: player?.uuid ?? who, accountId: Number(target), expectedAccountId });
      start(() => { if (r.ok) setReview(r.review); else setError(r.error); });
    });
  };
  const save = (reviewed: RedirectReview) => {
    setError(null);
    start(async () => {
      const r = await saveAccountRedirectAction({ playerUuid: reviewed.player.uuid, accountId: reviewed.target.accountId, note: cleanNote, expectedAccountId });
      start(() => {
        if (!r.ok) { setError(r.error); return; }
        setOpen(false);
        router.refresh();
      });
    });
  };

  const title = player ? `${current ? 'Edit' : 'Add'} redirect for ${playerLabel(player)}` : 'New redirect';
  return <>
    <button type="button" className={player ? 'btn btn-quiet' : 'btn btn-primary'} onClick={show} aria-label={player ? title : undefined}>
      {current ? 'Edit' : player ? 'Add redirect' : 'New redirect'}
    </button>
    <Dialog open={open} onClose={close} title={title} size="md"
      description={review ? 'Check the account and what changes, then confirm.' : 'A redirect sends a Minecraft account’s Vault payments to a government account instead of its personal wallet.'}
      actions={review
        ? <>
          <button type="button" className="btn btn-quiet" disabled={pending} onClick={back}>Back</button>
          {/* This button takes the place of Review, so the second click of a double-click on Review must not confirm. */}
          <button ref={primaryRef} type="button" className="btn btn-primary" disabled={pending} onClick={(e) => { if (e.detail <= 1) save(review); }}>{pending ? 'Saving…' : current ? 'Save changes' : 'Create redirect'}</button>
        </>
        : <>
          <button type="button" className="btn btn-quiet" disabled={pending} onClick={close}>Cancel</button>
          <button ref={primaryRef} type="submit" form={`${id}-form`} className="btn btn-primary" disabled={pending || !target || unchanged || (!player && !who.trim())}>{pending ? 'Checking…' : 'Review'}</button>
        </>}>
      <div className={`${styles.stack} ${styles.dialogContent}`}>
        {review
          ? <Review review={review} note={cleanNote} ref={reviewRef} />
          : <form ref={formRef} id={`${id}-form`} className={styles.stack} onSubmit={(e) => { e.preventDefault(); askReview(); }}>
            {player
              ? <p className={styles.hint}>Minecraft account: {player.name ?? 'no name on record'} <span className="mono">{player.uuid}</span></p>
              : <div className="field"><label className="field-label" htmlFor={`${id}-who`}>Player name or UUID</label>
                <input id={`${id}-who`} className="input" value={who} required maxLength={WHO_MAX} autoComplete="off" spellCheck={false} aria-describedby={`${id}-who-hint`} onChange={(e) => setWho(e.target.value)} />
                <span id={`${id}-who-hint`} className={styles.hint}>The Minecraft account that plugins pay through Vault. Use the UUID when no name is on record.</span>
              </div>}
            <div className="field"><label className="field-label" htmlFor={`${id}-target`}>Government account</label>
              <select id={`${id}-target`} className="select" value={target} required onChange={(e) => setTarget(e.target.value)}>
                <option value="">Choose an account</option>
                {options.map((t) => <option key={t.accountId} value={t.accountId}>{t.label}</option>)}
              </select>
            </div>
            <div className="field"><label className="field-label" htmlFor={`${id}-note`}>Note</label>
              <textarea id={`${id}-note`} className="input" rows={2} maxLength={NOTE_MAX} value={note} aria-describedby={`${id}-note-hint`} onChange={(e) => setNote(e.target.value)} />
              <span id={`${id}-note-hint`} className={styles.hint}>Why this redirect exists, for whoever reads it later.</span>
            </div>
          </form>}
        {error && <p role="alert" className="state-error">{error}</p>}
      </div>
    </Dialog>
  </>;
}

/** Removes a redirect after showing what Vault does for this player without it (`children`). */
export function RemoveRedirectButton({ player, accountId, accountLabel: account, children }: {
  player: RedirectPlayer;
  accountId: number;
  accountLabel: string;
  children: ReactNode;
}) {
  const router = useRouter();
  const [open, setOpen] = useState(false);
  const [pending, start] = useTransition();
  const [error, setError] = useState<string | null>(null);
  const confirmRef = useRefocusAfterRefusal(error);
  const close = () => { if (!pending) setOpen(false); };
  // See SaveRedirectButton for why the error is cleared outside the action and the outcome applied in its own transition.
  const remove = () => {
    setError(null);
    start(async () => {
      const r = await removeAccountRedirectAction({ playerUuid: player.uuid, expectedAccountId: accountId });
      start(() => {
        if (!r.ok) { setError(r.error); return; }
        setOpen(false);
        router.refresh();
      });
    });
  };
  const title = `Remove redirect for ${playerLabel(player)}`;
  return <>
    <button type="button" className="btn btn-quiet" aria-label={title} onClick={() => { setError(null); setOpen(true); }}>Remove</button>
    <Dialog open={open} onClose={close} title={`${title}?`} size="md"
      description={`Vault stops sending this Minecraft account’s payments to ${account}.`}
      actions={<>
        <button type="button" className="btn btn-quiet" disabled={pending} onClick={close}>Cancel</button>
        <button ref={confirmRef} type="button" className={`btn ${styles.danger}`} disabled={pending} onClick={remove}>{pending ? 'Removing…' : 'Remove redirect'}</button>
      </>}>
      <div className={`${styles.stack} ${styles.dialogContent}`}>
        {children}
        <p className={styles.hint}>{APPLIES}</p>
        {error && <p role="alert" className="state-error">{error}</p>}
      </div>
    </Dialog>
  </>;
}
