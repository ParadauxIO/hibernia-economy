import { PlayerDecision } from './PlayerDecision';
import Link from 'next/link';
import { notFound } from 'next/navigation';
import { MetricCard, MetricRow, Money, PageHeader, Section, TableWrap, Tag, When } from '@democracycraft/design-system';
import { hasPermission } from '@/lib/auth/policy';
import type { Viewer } from '@/lib/auth/viewer';
import { parseMoney, toDbString } from '@/lib/money';
import type { AppHref } from '@/lib/routes';
import { getDebits, type Params } from '@/lib/services/oversight';
import { PAGE_SIZE } from '@/lib/sql/oversight';
import { Control } from './Control';
import styles from './oversight.module.css';

const states = ['PENDING','ACTIVE','HELD','SUSPENDED','CANCELLED','REJECTED','EXPIRED'];
const label = (s: string) => s[0] + s.slice(1).toLowerCase();
function Status({ value }: { value: string }) {
  return <Tag tone={['HELD','SUSPENDED','RESERVED','FAILED'].includes(value) ? 'warn' : ['ACTIVE','COLLECTED'].includes(value) ? 'pos' : 'neutral'}>{label(value)}</Tag>;
}

export async function Debits({ viewer, admin, params }: { viewer: Viewer; admin: boolean; params: Params }) {
  const data = await getDebits(viewer, admin, params);
  if (!data) return <PageHeader title="Direct debits" subtitle="Direct debits are currently paused on this server." />;
  const { mandates, collections, changes, summary, filter, firmView, hasFirms, manage } = data;
  const { id, page, query, status, collection } = filter;
  const base = admin ? '/admin/direct-debits' : '/me/direct-debits';
  const view = firmView ? 'firm' : 'payer';
  const href = (options: Record<string, string>): AppHref =>
    `${base}?${new URLSearchParams({ view, ...options })}` as AppHref;
  const detail = id ? mandates[0] : null;
  if (id && !detail) notFound();
  const next = (p: number) => href({ ...(id ? { id } : { q: query, status, collection }), page: String(p) });
  const more = (collection || id ? collections : mandates).length > PAGE_SIZE;
  const canOpenTxn = hasPermission(viewer,'transactions.read') || (!admin && !firmView && hasPermission(viewer,'account.read'));
  return <>
    <PageHeader title={detail ? `Agreement #${id}` : 'Direct debits'} subtitle={detail ? detail.reference :
      admin ? 'Review payment agreements, investigate collections and resolve disputes.' :
      firmView ? 'Agreements your businesses collect from customers.' : 'Requests and payments from your personal account.'} />
    <div className={styles.links}>
      {detail ? <Link href={href({})}>← All agreements</Link> : !admin && hasFirms ?
        <Link className="btn btn-quiet" href={href({view: firmView ? 'payer' : 'firm'})}>{firmView ? 'My payments' : 'My businesses'}</Link> : null}
      <Link href="/docs/guides/direct-debits">How direct debits work</Link>
    </div>
    {summary && <MetricRow className={styles.summary ?? ""} label="All direct debits">
      <MetricCard label="Active agreements" value={summary.active} meta={`${summary.paused} held or suspended`} />
      <MetricCard label="Collected · 24 hours" value={<Money value={summary.day} />} />
      <MetricCard label="Collected · 7 days" value={<Money value={summary.week} />} />
      <MetricCard label="Collected · 30 days" value={<Money value={summary.month} />} />
      <MetricCard label="Failed · 30 days" value={summary.attempts ? (100 * summary.failed / summary.attempts).toFixed(1) + '%' : '—'}
        meta={`${summary.failed} failed of ${summary.attempts} completed collections`} />
      <MetricCard label="Awaiting recovery" value={<Link href={href({collection:'stale'})}>{summary.stale}</Link>} meta="Reserved for at least 5 minutes" />
    </MetricRow>}
    {!detail && <form className={styles.form} action={base}>
      <input type="hidden" name="view" value={view} />
      <label>Search<input type="search" name="q" maxLength={100} defaultValue={query} placeholder="Firm, player, account or #ID" /></label>
      <label>Agreement status<select name="status" defaultValue={status}><option value="">All statuses</option>
        {states.map(s => <option key={s} value={s}>{label(s)}</option>)}</select></label>
      <label>Show<select name="collection" defaultValue={collection}>
        <option value="">Agreements</option><option value="all">All collections</option>
        <option value="COLLECTED">Collected</option><option value="FAILED">Failed</option>
        <option value="RESERVED">Reserved</option><option value="stale">Awaiting recovery</option>
      </select></label>
      <button className="btn" type="submit">Apply</button><Link href={href({})}>Reset</Link>
    </form>}
    {!collection && <Section title={detail ? 'Payment terms' : 'Agreements'} description="Limits reset at midnight UTC each day, Monday or the first of the month. Reserved payments count towards the limit.">
      {!mandates.length ? <p>No matching agreements.</p> : <TableWrap label="Direct debit agreements">
        <table className="data-table"><thead><tr><th>Agreement</th><th>Customer</th><th>Status</th><th>Terms</th><th>Used this period</th><th>Remaining</th><th>Next due</th></tr></thead>
          <tbody>{mandates.slice(0,PAGE_SIZE).map(m => <tr key={m.id}>
            <th scope="row"><Link href={href({ id:m.id })}>#{m.id} · {m.firm}</Link><div className="dt-sub">{m.reference}</div></th>
            <td>{m.payer}</td><td><Status value={m.status} /></td>
            <td>{m.kind === 'ON_DEMAND' ? 'Up to ' : ''}<Money value={m.amount ?? m.cap} /> {m.period.toLowerCase()}</td>
            <td><Money value={m.committed} /></td>
            <td>{m.status === 'ACTIVE' ? <Money value={toDbString(parseMoney(m.cap)-parseMoney(m.committed))} /> : '—'}</td>
            <td>{m.status === 'ACTIVE' && m.next_due_at ? <When value={m.next_due_at} /> : '—'}</td>
          </tr>)}</tbody>
        </table></TableWrap>}
    </Section>}
    {detail && <>
      <dl className={styles.details}>
        <div><dt>Proposed by {detail.proposer}</dt><dd><When value={detail.proposed_at} /></dd></div>
        <div><dt>From → to</dt><dd>Account #{detail.payer_account_id} → #{detail.payee_account_id}</dd></div>
        {detail.status === 'PENDING' && <div><dt>Expires</dt><dd><When value={detail.expires_at} /></dd></div>}
        {detail.accepted_at && <div><dt>Approved by {detail.payer}</dt><dd><When value={detail.accepted_at} /></dd></div>}
        {detail.ended_at && <div><dt>Ended</dt><dd><When value={detail.ended_at} /> {detail.end_reason}</dd></div>}
        {detail.kind === 'RECURRING' && <div><dt>Missed periods</dt><dd>{detail.missed_periods}</dd></div>}
      </dl>
      {detail.status === 'HELD' && <p>Staff have paused new charges. Contact staff to review the hold.</p>}
      {!admin && !firmView && detail.status === 'PENDING' && (detail.unexpired ? <>
        <p>{detail.kind === 'RECURRING'
          ? 'Approval allows the first payment immediately. Subsequent payments start at each UTC period boundary.'
          : 'Approval allows charges up to the displayed limit each period.'}</p>
        <PlayerDecision id={detail.id} />
      </> : <p>This request has expired.</p>)}
      {!admin && !firmView && <p className={styles.note}>
        {detail.status === 'PENDING' && !!detail.unexpired && <>In Minecraft, approve with <code>/business debit accept {id}</code> or decline with <code>/business debit reject {id}</code>.</>}
        {detail.status === 'SUSPENDED' && <>Resume with <code>/business debit resume {id}</code>. </>}
        {['SUSPENDED','HELD','ACTIVE'].includes(detail.status) && <>Stop new charges in Minecraft with <code>/business debit revoke {id}</code>. Payments in progress can finish.</>}
      </p>}
      {manage && ['PENDING','ACTIVE','HELD','SUSPENDED'].includes(detail.status) &&
        <Section title="Manage agreement" description="Holds and cancellations stop new charges. Payments already in progress can finish. Releasing a hold can make a recurring payment due immediately.">
          <Control key={detail.status} type="mandate" id={id} expected={detail.status} />
        </Section>}
      {changes.length > 0 && <Section title="Staff history" description="Latest 50 changes">
        {changes.map((c,i) => <p key={i}><When value={c.changed_at} /> · {c.actor} · {label(c.previous_status)} → {label(c.new_status)} · {c.reason}</p>)}
      </Section>}
    </>}
    {(collection || detail) && <Section title="Collections" description="Most recently updated first. Reserved payments are waiting for confirmation.">
      {!collections.length ? <p>No matching collections.</p> : <TableWrap label="Direct debit collections">
        <table className="data-table"><thead><tr><th>Collection</th><th>Agreement</th><th>Updated</th><th>Status</th><th>Amount</th><th>Attempts</th><th>Transaction</th></tr></thead>
          <tbody>{collections.slice(0,PAGE_SIZE).map(c => <tr key={c.id}>
            <th scope="row">#{c.id}<div className="dt-sub">{c.memo}</div></th>
            <td><Link href={href({id:c.mandate})}>#{c.mandate} · {c.firm}</Link><div className="dt-sub">{c.payer}</div></td>
            <td><When value={c.updated_at} /></td>
            <td><Status value={c.status} /><div className="dt-sub">{c.stale ? 'Awaiting recovery' : c.failure}</div></td>
            <td><Money value={c.amount} /></td><td>{c.attempts}</td>
            <td>{c.txn ? canOpenTxn ? <Link href={`/transactions/${c.txn}`}>#{c.txn}</Link> : '#'+c.txn : '—'}</td>
          </tr>)}</tbody>
        </table></TableWrap>}
    </Section>}
    {(page > 0 || more) && <nav aria-label="Results" className={styles.links}>
      {page > 0 && <Link href={next(page-1)}>Previous</Link>}Page {page+1}{more && <Link href={next(page+1)}>Next</Link>}
    </nav>}
  </>;
}
