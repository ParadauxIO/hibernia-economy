// The shared way for an admin client to show a success-with-note: the change was
// made, but its audit row could not be written (see lib/audit AUDIT_NOTE). It is a
// status, not an error, because repeating the change is the wrong response; the
// note itself says to check the audit log first.

/** Renders nothing without a note. */
export function ActionNote({ note, className = '' }: { note?: string | null; className?: string }) {
  if (!note) return null;
  return <p role="status" data-action-note className={`state-warn ${className}`.trim()}>{note}</p>;
}
