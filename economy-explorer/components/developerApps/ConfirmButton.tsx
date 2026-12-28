'use client';

/** A button for something that cannot be undone: asks first. */
export function ConfirmButton({ confirm: question, onConfirm, children, disabled, label }: {
  confirm: string; onConfirm: () => void; children: React.ReactNode; disabled?: boolean; label?: string;
}) {
  return <button type="button" className="btn" disabled={disabled} aria-label={label}
    onClick={() => { if (window.confirm(question)) onConfirm(); }}>{children}</button>;
}
