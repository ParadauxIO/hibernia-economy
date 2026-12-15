'use client';

import { useState, useTransition } from 'react';
import { useRouter } from 'next/navigation';
import type { accessSnapshot } from '@/lib/sql/firmAccess';
import { saveFirmRole } from '@/lib/actions/firmAccess';
import { grantSources } from '@/lib/firmPermissions';
import './access.css';

type Snapshot = NonNullable<Awaited<ReturnType<typeof accessSnapshot>>>;
type Role = Snapshot['roles'][number];

export function Editor({ id, data }: { id: number; data: Snapshot }) {
  const router = useRouter();
  const [selected, select] = useState<string | null>(data.roles[0]?.name ?? null);
  const [notice, setNotice] = useState('');
  const [dirty, setDirty] = useState(false);
  const [pending, start] = useTransition();
  const role = data.roles.find(r => r.name === selected);
  const choose = (next: string | null) => {
    if (selected === next || (dirty && !window.confirm('Discard unsaved changes to this role?'))) return;
    setDirty(false);
    setNotice('');
    select(next);
  };
  return <section className="firm-access">
    <h2>Roles and permissions</h2>
    <p>Rank sets promotion order. Only the proprietor can transfer or disband the firm.</p>
    {notice && <p role="status">{notice}</p>}
    <div className="access-columns">
      <nav aria-label="Firm roles">
        <h3>Roles <small>{data.roles.length}</small></h3>
        {data.roles.map(r => <button key={r.name} disabled={pending} aria-pressed={selected === r.name}
          onClick={() => choose(r.name)}>
          <span>{r.rank_order} · {r.name}</span><small>{r.employees?.split(',').length ?? 0} staff</small>
        </button>)}
        {data.canEdit && <button disabled={pending} aria-pressed={selected === null} onClick={() => choose(null)}>+ New role</button>}
      </nav>
      {(role || data.canEdit) && <RoleForm key={JSON.stringify([data.revision, selected])}
        data={data} role={role} pending={pending} setDirty={setDirty}
        save={(name, rank, actions, remove, fail) => start(async () => {
          setNotice('');
          try {
            const result = await saveFirmRole(id, {
              name: role?.name ?? name, newName: name, rank, actions,
              operation: remove ? 'DELETE' : role ? 'SAVE' : 'CREATE', revision: data.revision,
            });
            if (result) return fail(result);
            setDirty(false);
            setNotice(remove ? 'Role deleted.' : name + ' saved. Changes apply on the next access check.');
            select(remove ? data.roles[0]?.name ?? null : name);
            router.refresh();
          } catch {
            fail('Save could not be confirmed. Reload and check the role before retrying.');
          }
        })} />}
    </div>
    {data.canEdit && <details><summary>Recent access changes</summary>
      {data.history.length === 0 && <p>No changes yet.</p>}
      {data.history.map(h => <p key={h.id}>{h.changed_at.toISOString()} · {h.actor} · {h.operation}<br/>{h.details}</p>)}
    </details>}
  </section>;
}

function RoleForm({ role, data, pending, setDirty, save }: {
  role: Role | undefined;
  data: Snapshot;
  pending: boolean;
  setDirty: (dirty: boolean) => void;
  save: (name: string, rank: number, grants: string[], remove: boolean, fail: (message: string) => void) => void;
}) {
  const initialRank = role?.rank_order ?? (data.roles.at(-1)?.rank_order ?? 0) + 1;
  const original = role?.grants?.split(',') ?? [];
  const [error, setError] = useState('');
  const [name, rename] = useState(role?.name ?? '');
  const [rank, reorder] = useState(initialRank);
  const [chosen, setChosen] = useState(original);
  const [query, search] = useState('');
  const [filter, setFilter] = useState('All');
  const owner = !!role && role === data.roles[0];
  const changed = (p: string) => original.includes(p) !== chosen.includes(p);
  const applies = (p: string, grants: string[]) => grantSources(p).some(g => grants.includes(g));
  const allNodes = data.actions.map(a => a.permission);
  const gained = allNodes.filter(p => applies(p, chosen) && !applies(p, original));
  const lost = allNodes.filter(p => applies(p, original) && !applies(p, chosen));
  const changes = allNodes.filter(changed);
  const term = query.trim().toLowerCase().replace(/\.\*$/, '.');
  const matches = data.actions.filter(({permission: p, description, area}) =>
    [p, description, area].some(v => v.toLowerCase().includes(term)) &&
    (filter === 'All' || (filter === 'Granted' && applies(p, chosen)) ||
     (filter === 'Missing' && !applies(p, chosen)) || (filter === 'Changed' && changed(p))));
  const disabled = pending || !data.canEdit;
  function update(nodes: string[], add: boolean) {
    setChosen(add ? [...new Set([...chosen, ...nodes])] : chosen.filter(p => !nodes.includes(p)));
    setDirty(true);
  }
  function submit(remove: boolean) {
    if (disabled || (remove && !window.confirm('Delete ' + role?.name + ' and revoke its grants?'))) return;
    setError('');
    save(name.trim(), rank, chosen, remove, setError);
  }
  return <form onSubmit={e => { e.preventDefault(); submit(false); }}>
    <h3>{role?.name ?? 'New role'} <small>{chosen.length} direct grants</small></h3>
    <p>{owner ? 'The proprietor has every permission through ownership. These grants apply to employees holding this rank.' :
      'Affected employees · ' + (role?.employees ?? 'None')}</p>
    {data.canEdit && <div className="role-fields">
      <label>Name <input required disabled={pending} maxLength={64} value={name} onChange={e => { rename(e.target.value); setDirty(true); }} /></label>
      <label>Rank <input required type="number" min={owner ? initialRank : 1} disabled={owner || pending} value={rank}
        onChange={e => { reorder(Number(e.target.value)); setDirty(true); }} /></label>
    </div>}
    <div className="node-tools">
      <input type="search" aria-label="Search permissions" placeholder="Search nodes or descriptions, e.g. chestshop.*"
        value={query} onChange={e => search(e.target.value)} onKeyDown={e => { if (e.key === 'Enter') e.preventDefault(); }} />
      <div className="node-filters">{['All', 'Granted', 'Missing', 'Changed'].map(f =>
        <button key={f} type="button" aria-pressed={filter === f} onClick={() => setFilter(f)}>{f}</button>)}
        <small>{matches.length} of {allNodes.length}</small>
      </div>
    </div>
    <div className="node-list">
      {!matches.length && <p>No permissions match these filters.</p>}
      {[...new Set(matches.map(a => a.area))].map(area => {
        const actions = matches.filter(a => a.area === area);
        const codes = actions.map(a => a.permission);
        const all = codes.every(p => chosen.includes(p));
        return <section key={area} aria-label={area}>
          <div className="node-group"><strong>{area}</strong>
            {data.canEdit && codes.length > 1 && <button type="button" disabled={pending}
              onClick={() => update(codes, !all)}>{all ? 'Clear' : 'Grant'} {codes.length} shown</button>}
          </div>
          {actions.map(({permission: p, description}) => {
            const direct = chosen.includes(p);
            const source = grantSources(p).find(g => chosen.includes(g));
            return <label className="node-row" key={p} data-changed={changed(p)}>
              <input type="checkbox" disabled={disabled} checked={direct} onChange={e => update([p], e.target.checked)} />
              <span><code>{p}</code><small>{description}</small></span>
              <small>{direct ? changed(p) ? 'Added' : 'Granted' : source ? 'Via ' + source : changed(p) ? 'Removed' : 'Missing'}</small>
            </label>;
          })}
        </section>;
      })}
    </div>
    {data.canEdit && <div className="role-review">
      {changes.length > 0 && <details open><summary>{changes.length} direct grant {changes.length === 1 ? 'change' : 'changes'}</summary>
        <p>{changes.map(p => (chosen.includes(p) ? '+ ' : '− ') + p).join(' · ')}</p>
        <p>Granting · {gained.join(', ') || 'None'}<br/>Revoking · {lost.join(', ') || 'None'}</p>
      </details>}
      {rank > Math.max(0, ...data.roles.filter(r => r !== role).map(r => r.rank_order)) &&
        <p>New employees will start in this role. Review its permissions before hiring.</p>}
      {gained.some(p => ['roles.manage','staff.assign','staff.promote'].includes(p)) &&
        <p className="role-warning">This change lets employees grant powerful roles or permissions. Check who holds this role.</p>}
      {error && <p role="alert">{error}</p>}
      <div className="node-filters">
        <button type="submit" disabled={pending || !name.trim()}>{pending ? 'Saving…' : 'Save role'}</button>
        <button type="button" disabled={pending} onClick={() => {
          rename(role?.name ?? ''); reorder(initialRank); setChosen(original); setDirty(false); setError('');
        }}>Reset</button>
        {role && !owner && <button type="button" disabled={pending || !!role.employees}
          onClick={() => submit(true)}>Delete role</button>}
        {role?.employees && !owner && <small>Reassign employees before deleting.</small>}
      </div>
    </div>}
  </form>;
}
