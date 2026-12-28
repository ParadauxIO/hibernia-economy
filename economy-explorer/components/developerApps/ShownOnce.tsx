'use client';
import { CopyButton } from '@/components/entity/CopyButton';

/** A new token or secret: shown in this page's memory only, until dismissed or left. */
export function ShownOnce({ title, value, children, onDismiss }: {
  title: string; value: string; children?: React.ReactNode; onDismiss: () => void;
}) {
  return <div className="state-warn da-once" role="status">
    <strong>{title}</strong>
    <span>Copy it now. It will not be shown again, and anyone who has it can use it.</span>
    <code className="da-value">{value}</code>
    {children}
    <div className="da-actions">
      <CopyButton value={value} label="Copy" className="btn" title="Copy to clipboard" />
      <button type="button" className="btn btn-quiet" onClick={onDismiss}>I have saved it</button>
    </div>
  </div>;
}
