import Link from 'next/link';
import { notFound } from 'next/navigation';
import { MetricCard, MetricRow, Money, PageHeader, Section, TableWrap, When } from '@democracycraft/design-system';
import { hasPermission } from '@/lib/auth/policy';
import type { Viewer } from '@/lib/auth/viewer';
import { getKey } from '@/lib/services/oversight';
import { PAGE_SIZE } from '@/lib/sql/oversight';
import { parseMoney, toDbString } from '@/lib/money';
import { Control } from './Control';
import styles from './oversight.module.css';

function limit(value: string | null) {
  return value == null ? 'Unlimited' : <Money value={value} />;
}

export async function KeyDetail({ viewer, admin, id, page }: { viewer: Viewer; admin: boolean; id: string; page: number }) {
  const result = await getKey(viewer, admin, id, page);
  if (!result) notFound();
  const { key, events, edits, payments } = result;
  const state = key.revoked ? 'Revoked' : key.expires_at <= new Date() ? 'Expired' : 'Active';
  const available = key.daily_limit == null ? null : parseMoney(key.daily_limit) - parseMoney(key.today);
  return <>
    <PageHeader eyebrow={<Link href={admin ? '/admin/api-keys' : '/me/developer'}>← API keys</Link>}
      title={`Government key #${id}`} subtitle={`${key.account} (#${key.account_id}) · Issued by ${key.owner} · ${state}`} />
    <MetricRow label="Spending by key">
      <MetricCard label="Today · UTC" value={<Money value={key.today} />} />
      <MetricCard label="Daily allowance left" value={limit(available == null ? null : toDbString(available < 0n ? 0n : available))} />
      <MetricCard label="Last 30 days" value={<Money value={key.month} />} />
      <MetricCard label="Since tracking began" value={<Money value={key.total} />} />
    </MetricRow>
    <dl className={styles.details}>
      <div><dt>Per payment</dt><dd>{limit(key.payment_limit)}</dd></div>
      <div><dt>Daily limit</dt><dd>{limit(key.daily_limit)}</dd></div>
      <div><dt>Last authenticated</dt><dd>{key.last_used ? <When value={key.last_used} /> : 'No recorded use'}</dd></div>
      <div><dt>Expires</dt><dd><When value={key.expires_at} /></dd></div>
    </dl>
    {admin && !key.revoked && hasPermission(viewer,'api_keys.limits') &&
      <Section title="Spending limits" description="Leave a field blank for unlimited spending or enter zero to stop payments. Daily spending resets at midnight UTC. Changes and token rotation retain today’s spending.">
        <Control key={key.revision} type="limits" id={id} revision={key.revision} payment={key.payment_limit ?? ''} daily={key.daily_limit ?? ''} />
      </Section>}
    {!admin && <p className={styles.note}>{!key.revoked && <>Revoke in Minecraft with <code>/treasuryapi government revoke {id}</code>. </>}<Link href="/docs/guides/government-api-keys">Manage government tokens</Link></p>}
    <Section title="Payments" description="Only settled payments attributed to this key since tracking began. Older account transactions cannot be attributed to individual keys.">
      {payments.length === 0 ? <p>No recorded payments.</p> : <TableWrap label="Key payments"><table className="data-table">
        <thead><tr><th>Transaction</th><th>When</th><th>Amount</th></tr></thead>
        <tbody>{payments.slice(0,PAGE_SIZE).map(p => <tr key={p.txn}>
          <th scope="row">{hasPermission(viewer,'transactions.read') ? <Link href={`/transactions/${p.txn}`}>#{p.txn}</Link> : '#'+p.txn}</th>
          <td><When value={p.paid_at} /></td><td><Money value={p.amount} /></td>
        </tr>)}</tbody>
      </table></TableWrap>}
      <div className={styles.links}>{page > 0 && <Link href={`?page=${page-1}`}>Previous</Link>}
        {payments.length > PAGE_SIZE && <Link href={`?page=${page+1}`}>Next</Link>}</div>
    </Section>
    <Section title="Key history" description="Latest 50 credential events. A rotation invalidates the previous token.">
      {admin && hasPermission(viewer, "audit.read") && <Link href={`/admin/audit?f=target:in:api_key&f=targetId:eq:${id}`}>View staff audit log</Link>}
      {events.length === 0 ? <p>No recorded events.</p> : events.map((e,i) =>
        <p key={i}><When value={e.changed_at} /> · {e.event_type} · Key owner {e.owner}</p>)}
    </Section>
    {edits.length > 0 && <Section title="Limit changes" description="Latest 50 changes">
      {edits.map((e,i) => <p key={i}><When value={e.changed_at} /> · {e.actor} · Per payment {limit(e.payment_limit)} · Daily {limit(e.daily_limit)} · {e.reason}</p>)}
    </Section>}
  </>;
}
