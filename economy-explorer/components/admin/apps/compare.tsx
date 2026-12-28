import type { ReactNode } from 'react';
import { Tag } from '@democracycraft/design-system';
import styles from '@/app/admin/admin.module.css';

export interface CompareField {
  label: ReactNode;
  /** Plain values, used to say whether the field changed. */
  approved: string | null | undefined;
  pending: string | null | undefined;
  render?: (value: string) => ReactNode;
}

const shown = (field: CompareField, value: string | null | undefined) =>
  (value ? field.render?.(value) ?? value : <span className="muted">None</span>);

/** A link only for web addresses; anything else is shown as the text it is. */
export function webLink(value: string): ReactNode {
  return /^https?:\/\//i.test(value) ? <a href={value} target="_blank" rel="noreferrer noopener">{value}</a> : value;
}

/**
 * The approved version beside the one under review, field by field; stacked on
 * a phone. With only one of the two, just that column is shown.
 */
export function VersionCompare({ fields, hasApproved, hasPending }: { fields: CompareField[]; hasApproved: boolean; hasPending: boolean }) {
  const both = hasApproved && hasPending;
  return (
    <dl className={styles.compare}>
      {fields.map((field, i) => (
        <div key={i} className={styles.compareRow}>
          <dt>{field.label}{both && (field.approved ?? '') !== (field.pending ?? '') && <> <Tag tone="warn">Changed</Tag></>}</dt>
          {hasApproved && <dd><span className={styles.compareSide}>Approved</span>{shown(field, field.approved)}</dd>}
          {hasPending && <dd><span className={styles.compareSide}>Under review</span>{shown(field, field.pending)}</dd>}
        </div>
      ))}
    </dl>
  );
}
