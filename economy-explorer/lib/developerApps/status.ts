// Plain words and tag tones for app and grant states. Pure.
import { isUuid } from '@/lib/util/ids';

type Tone = 'neutral' | 'pos' | 'neg' | 'warn';

export function appState(app: { status: string; state: string | null; live: boolean }): { text: string; tone: Tone } {
  if (app.status === 'SUSPENDED') return { text: 'Suspended', tone: 'neg' };
  switch (app.state) {
    case 'SUBMITTED': return { text: app.live ? 'Approved, changes waiting for review' : 'Waiting for review', tone: 'warn' };
    case 'CHANGES_REQUESTED': return { text: 'Changes requested', tone: 'warn' };
    case 'REJECTED': return { text: app.live ? 'Approved, last change rejected' : 'Rejected', tone: 'neg' };
    case 'DRAFT': return { text: app.live ? 'Approved, draft in progress' : 'Draft', tone: 'neutral' };
    default: return app.live ? { text: 'Approved', tone: 'pos' } : { text: 'Draft', tone: 'neutral' };
  }
}

/** A grant whose end date has passed reads as expired even before anything marks it. */
export function grantState(grant: { status: string; expiresAt: Date | null }, now = new Date()): { text: string; tone: Tone; live: boolean } {
  const expired = grant.expiresAt !== null && grant.expiresAt <= now;
  if (expired && (grant.status === 'ACTIVE' || grant.status === 'PENDING')) return { text: 'Expired', tone: 'neutral', live: false };
  switch (grant.status) {
    case 'ACTIVE': return { text: 'Connected', tone: 'pos', live: true };
    case 'PENDING': return { text: 'Waiting for confirmation in game', tone: 'warn', live: true };
    case 'DECLINED': return { text: 'Declined', tone: 'neutral', live: false };
    case 'REVOKED': return { text: 'Revoked', tone: 'neutral', live: false };
    default: return { text: 'Expired', tone: 'neutral', live: false };
  }
}

/** A personal account's stored name is its owner's id, which means nothing to a reader. */
export function accountText(name: string | null): string {
  return name && !isUuid(name) ? name : 'Personal account';
}
