import { ActionNote } from '@/components/admin/ActionNote';

export function Feedback({ error, note }: { error: string | null; note: string | null }) {
  return <>
    {error && <p className="state-error" role="alert">{error}</p>}
    <ActionNote note={note} />
  </>;
}
