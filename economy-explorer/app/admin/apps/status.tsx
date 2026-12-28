import { Tag } from '@democracycraft/design-system';
import type { AppStatus } from '@/lib/sql/developerAppsAdmin';

export function StatusTag({ status }: { status: AppStatus }) {
  return <Tag tone={status === 'ACTIVE' ? 'pos' : status === 'SUSPENDED' ? 'neg' : 'neutral'}>{status.charAt(0) + status.slice(1).toLowerCase()}</Tag>;
}
