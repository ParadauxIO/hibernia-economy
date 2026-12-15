import 'server-only';
import { sql } from 'kysely';
import { db, uuidToBin } from '@/lib/db';

export type Scope = { mode: 'admin' } | { mode: 'payer'; uuid: string } | { mode: 'firm'; ids: number[] };
export type Filter = { id: string; query: string; status: string; collection: string; page: number };
export const PAGE_SIZE = 25;

interface Mandate {
  id: string; firm: string; payer: string; proposer: string; reference: string; kind: string; period: string;
  cap: string; amount: string | null; status: string; committed: string; payer_account_id: number; payee_account_id: number;
  proposed_at: Date; expires_at: Date; unexpired: number; accepted_at: Date | null; next_due_at: Date | null; ended_at: Date | null;
  end_reason: string | null; missed_periods: number;
}
interface Collection {
  id: string; mandate: string; firm: string; payer: string; status: string; amount: string; updated_at: Date;
  txn: string | null; attempts: number; memo: string | null; failure: string | null; stale: number; period_start: Date;
}
interface Change { actor: string; previous_status: string; new_status: string; reason: string; changed_at: Date }

function scopeWhere(scope: Scope) {
  if (scope.mode === 'admin') return sql`1=1`;
  if (scope.mode === 'payer') return sql`m.payer_uuid_bin=${uuidToBin(scope.uuid)}`;
  return scope.ids.length ? sql`m.firm_id IN (${sql.join(scope.ids)})` : sql`1=0`;
}
const parties = sql`FROM direct_debit_mandate m LEFT JOIN firm f ON f.firm_id=m.firm_id LEFT JOIN accounts a ON a.account_id=m.payee_account_id
  LEFT JOIN economy_players p ON p.player_uuid_bin=m.payer_uuid_bin`;
const names = sql`COALESCE(f.display_name,CONCAT('Government · ',a.display_name)) AS firm, COALESCE(p.current_name,BIN_TO_UUID(m.payer_uuid_bin)) AS payer`;
const stale = sql`c.status='RESERVED' AND c.updated_at<=UTC_TIMESTAMP()-INTERVAL 5 MINUTE`;

export async function debitRows(scope: Scope, filter: Filter) {
  const { query, id, status, collection, page } = filter;
  const where = [scopeWhere(scope)];
  if (id) where.push(sql`m.mandate_id=CAST(${id} AS UNSIGNED)`);
  if (query && !id) {
    const n = query.replace(/^#/, '');
    where.push(sql`(LOCATE(${query}, COALESCE(f.display_name,a.display_name))>0 OR LOCATE(${query},p.current_name)>0
      OR LOCATE(${query},m.reference)>0 OR CAST(m.mandate_id AS CHAR)=${n}
      OR CAST(m.payer_account_id AS CHAR)=${n} OR CAST(m.payee_account_id AS CHAR)=${n})`);
  }
  if (status && !id) where.push(sql`m.status=${status}`);
  const mandates = collection && !id ? [] : (await sql<Mandate>`
    SELECT CAST(m.mandate_id AS CHAR) AS id, ${names}, m.reference, m.kind, m.period, m.status,
      m.amount, m.cap, m.proposed_at, m.expires_at, (m.expires_at>UTC_TIMESTAMP()) AS unexpired, m.accepted_at, m.ended_at, m.end_reason,
      m.next_due_at, m.missed_periods, m.payer_account_id, m.payee_account_id,
      COALESCE(proposer.current_name,BIN_TO_UUID(m.proposed_by_uuid_bin)) AS proposer,
      COALESCE((SELECT SUM(c.amount) FROM direct_debit_collection c
        WHERE c.mandate_id=m.mandate_id AND c.status IN ('COLLECTED','RESERVED')
          AND c.period_start=CASE m.period WHEN 'DAILY' THEN UTC_DATE()
            WHEN 'WEEKLY' THEN DATE_SUB(UTC_DATE(),INTERVAL WEEKDAY(UTC_DATE()) DAY)
            ELSE DATE_SUB(UTC_DATE(),INTERVAL (DAYOFMONTH(UTC_DATE())-1) DAY) END),0) AS committed
    ${parties} LEFT JOIN economy_players proposer ON proposer.player_uuid_bin=m.proposed_by_uuid_bin
    WHERE ${sql.join(where,sql` AND `)}
    ORDER BY FIELD(m.status,'PENDING','HELD','SUSPENDED','ACTIVE','CANCELLED','EXPIRED','REJECTED'), m.mandate_id DESC
    LIMIT ${PAGE_SIZE + 1} OFFSET ${id ? 0 : page * PAGE_SIZE}`.execute(db)).rows;

  if (collection === 'stale') where.push(stale);
  else if (collection && collection !== 'all') where.push(sql`c.status=${collection}`);
  const collections = !collection && !id ? [] : (await sql<Collection>`
    SELECT CAST(c.collection_id AS CHAR) AS id, CAST(m.mandate_id AS CHAR) AS mandate, ${names},
      c.status,c.amount,c.updated_at,c.attempts,c.memo,c.period_start, CAST(c.txn_id AS CHAR) AS txn,
      (${stale}) AS stale, ${scope.mode === 'admin' ? sql`c.failure_reason` : sql`NULL`} AS failure
    ${parties} JOIN direct_debit_collection c ON c.mandate_id=m.mandate_id
    WHERE ${sql.join(where,sql` AND `)}
    ORDER BY c.updated_at DESC,c.collection_id DESC LIMIT ${PAGE_SIZE + 1} OFFSET ${page * PAGE_SIZE}`.execute(db)).rows;
  const changes = scope.mode !== 'admin' || !id ? [] : (await sql<Change>`
    SELECT COALESCE(p.current_name,BIN_TO_UUID(i.actor_uuid_bin)) AS actor,i.previous_status,i.new_status,i.reason,i.changed_at
    FROM direct_debit_intervention i LEFT JOIN economy_players p ON p.player_uuid_bin=i.actor_uuid_bin
    WHERE i.mandate_id=CAST(${id} AS UNSIGNED) ORDER BY i.intervention_id DESC LIMIT 50`.execute(db)).rows;
  return { mandates, collections, changes };
}

export async function debitSummary() {
  const result = await sql<{active: number; paused: number; stale: number; failed: number; attempts: number;
    day: string; week: string; month: string}>`
    SELECT (SELECT COUNT(*) FROM direct_debit_mandate WHERE status='ACTIVE') active,
      (SELECT COUNT(*) FROM direct_debit_mandate WHERE status IN ('SUSPENDED','HELD')) paused,
      (SELECT COUNT(*) FROM direct_debit_collection c WHERE ${stale}) stale,
      COUNT(IF(status='FAILED',1,NULL)) failed, COUNT(IF(status<>'RESERVED',1,NULL)) attempts,
      COALESCE(SUM(IF(status='COLLECTED' AND updated_at>=UTC_TIMESTAMP()-INTERVAL 1 DAY,amount,0)),0) day,
      COALESCE(SUM(IF(status='COLLECTED' AND updated_at>=UTC_TIMESTAMP()-INTERVAL 7 DAY,amount,0)),0) week,
      COALESCE(SUM(IF(status='COLLECTED',amount,0)),0) month
    FROM direct_debit_collection WHERE updated_at>=UTC_TIMESTAMP()-INTERVAL 30 DAY`.execute(db);
  return result.rows[0]!;
}

interface KeyInfo {
  key_id: number; account_id: number; account: string; owner: string; expires_at: Date; revoked: number;
  last_used: Date | null; payment_limit: string | null; daily_limit: string | null; revision: number; today: string;
  total: string; month: string;
}
interface Payment { txn: string; amount: string; paid_at: Date }
interface Event { event_type: string; changed_at: Date; owner: string }
interface LimitEdit { actor: string; reason: string; changed_at: Date; payment_limit: string | null; daily_limit: string | null }

export async function governmentKey(id: number, ownerUuid: string | null, page: number) {
  const key = (await sql<KeyInfo>`
    SELECT k.key_id,k.account_id,a.display_name AS account,COALESCE(p.current_name,BIN_TO_UUID(k.owner_uuid_bin)) AS owner,
      k.revoked,k.expires_at,g.last_used,g.payment_limit,g.daily_limit,COALESCE(g.revision,0) revision,
      IF(g.spent_day=UTC_DATE(),g.spent,0) today,
      (SELECT COALESCE(SUM(amount),0) FROM government_key_payment WHERE key_id=k.key_id) total,
      (SELECT COALESCE(SUM(amount),0) FROM government_key_payment WHERE key_id=k.key_id AND paid_at>=UTC_TIMESTAMP()-INTERVAL 30 DAY) month
    FROM api_keys k JOIN accounts a ON a.account_id=k.account_id LEFT JOIN economy_players p ON p.player_uuid_bin=k.owner_uuid_bin
    LEFT JOIN government_key_policy g ON g.key_id=k.key_id
    WHERE k.key_id=${id} AND k.key_type='GOVERNMENT'
      ${ownerUuid ? sql`AND k.owner_uuid_bin=${uuidToBin(ownerUuid)}` : sql``}`.execute(db)).rows[0];
  if (!key) return null;
  const payments = (await sql<Payment>`SELECT CAST(txn_id AS CHAR) txn, amount, paid_at FROM government_key_payment
    WHERE key_id=${id} ORDER BY paid_at DESC, txn_id DESC LIMIT ${PAGE_SIZE + 1} OFFSET ${page * PAGE_SIZE}`.execute(db)).rows;
  const events = (await sql<Event>`SELECT e.event_type,e.changed_at,COALESCE(p.current_name,BIN_TO_UUID(e.owner_uuid_bin)) owner
    FROM government_key_event e LEFT JOIN economy_players p ON p.player_uuid_bin=e.owner_uuid_bin
    WHERE e.key_id=${id} ORDER BY e.event_id DESC LIMIT 50`.execute(db)).rows;
  const edits = ownerUuid ? [] : (await sql<LimitEdit>`
    SELECT COALESCE(p.current_name,BIN_TO_UUID(l.actor_uuid_bin)) actor,l.reason,l.changed_at,l.payment_limit,l.daily_limit
    FROM government_key_limit_change l LEFT JOIN economy_players p ON p.player_uuid_bin=l.actor_uuid_bin
    WHERE l.key_id=${id} ORDER BY l.revision DESC LIMIT 50`.execute(db)).rows;
  return { key, payments, events, edits };
}

export async function pendingDebits(uuid: string) {
  const result = await sql<{ total: number }>`
    SELECT COUNT(*) AS total FROM direct_debit_mandate
    WHERE payer_uuid_bin=${uuidToBin(uuid)} AND status='PENDING' AND expires_at>UTC_TIMESTAMP()
  `.execute(db);
  return Number(result.rows[0]?.total ?? 0);
}

export async function outstandingFines(uuid: string) {
  return (await sql<{ id: string; department: string; reason: string; amount: string }>`
    SELECT CAST(n.notice_id AS CHAR) AS id, a.display_name AS department, n.reason, n.amount
    FROM government_fine_notice n JOIN accounts a ON a.account_id=n.gov_account_id
    WHERE n.player_uuid_bin=${uuidToBin(uuid)} AND n.fine_id IS NULL AND n.cancelled_at IS NULL
    ORDER BY n.notice_id LIMIT 50
  `.execute(db)).rows;
}
