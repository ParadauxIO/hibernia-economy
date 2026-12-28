'use client';
import { useRouter } from 'next/navigation';
import { useState } from 'react';
import { Feedback } from '@/components/developerApps/Feedback';
import { useAction } from '@/components/developerApps/useAction';
import { createAppAction, saveDraftAction } from '@/lib/actions/developerApps';
import { APP_PERMISSIONS, APP_PERMISSION_TEXT } from '@/lib/developerApps/permissions';

export interface AppFormValues {
  name: string; description: string; permissions: string[]; permissionReason: string;
  returnUrl: string; websiteUrl: string; discordUrl: string; sourceUrl: string;
  supportContact: string; discordHandle: string; backupContact: string; hostingProvider: string;
}

export const EMPTY_APP: AppFormValues = {
  name: '', description: '', permissions: [], permissionReason: '', returnUrl: '', websiteUrl: '', discordUrl: '',
  sourceUrl: '', supportContact: '', discordHandle: '', backupContact: '', hostingProvider: '',
};

type TextKey = Exclude<keyof AppFormValues, 'permissions'>;

/** Registers a new app, or saves the open draft of one that exists. */
export function AppForm({ appId, initial, firms = [] }: {
  appId?: string; initial: AppFormValues; firms?: { firmId: number; name: string }[];
}) {
  const router = useRouter();
  const { pending, error, note, run } = useAction();
  const [values, setValues] = useState(initial);
  const [owner, setOwner] = useState('');
  const [saved, setSaved] = useState(false);

  const field = (key: TextKey, label: string, options: { max: number; required?: boolean; long?: boolean; url?: boolean; hint?: string }) => {
    const props = {
      className: 'input', name: key, value: values[key], maxLength: options.max, required: options.required,
      onChange: (e: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) => { setSaved(false); setValues((v) => ({ ...v, [key]: e.target.value })); },
      ...(options.hint && { 'aria-describedby': `app-${key}-hint` }),
    };
    return <div className="field">
      <label className="field"><span className="field-label">{label}{options.required ? '' : ' (optional)'}</span>
        {options.long ? <textarea {...props} /> : <input {...props} type={options.url ? 'url' : 'text'} />}
      </label>
      {options.hint && <p className="da-hint" id={`app-${key}-hint`}>{options.hint}</p>}
    </div>;
  };

  return <form className="da-form" onSubmit={(e) => {
    e.preventDefault();
    setSaved(false);
    if (appId) run(() => saveDraftAction(appId, values), () => setSaved(true));
    else run(() => createAppAction(values, owner ? Number(owner) : null), (r) => router.push(`/me/developer/apps/${r.appId}`));
  }}>
    {!appId && firms.length > 0 && <label className="field"><span className="field-label">Owner</span>
      <select className="select" value={owner} onChange={(e) => setOwner(e.target.value)}>
        <option value="">Me</option>
        {firms.map((f) => <option key={f.firmId} value={f.firmId}>Firm: {f.name}</option>)}
      </select>
    </label>}
    {field('name', 'Name', { max: 64, required: true })}
    {field('description', 'What the app does', { max: 1000, required: true, long: true })}
    <fieldset className="da-fieldset">
      <legend className="field-label">Permissions it asks for</legend>
      {APP_PERMISSIONS.map((p) => <label key={p} className="da-check">
        <input type="checkbox" checked={values.permissions.includes(p)} onChange={(e) => {
          setSaved(false);
          setValues((v) => ({ ...v, permissions: e.target.checked ? [...v.permissions, p] : v.permissions.filter((x) => x !== p) }));
        }} />
        <span><strong>{APP_PERMISSION_TEXT[p].label}.</strong> {APP_PERMISSION_TEXT[p].plain}</span>
      </label>)}
    </fieldset>
    {field('permissionReason', 'Why it needs them', { max: 1000, required: true, long: true, hint: 'Staff read this when they review the app.' })}
    {field('returnUrl', 'Return URL', { max: 2048, url: true, hint: 'Where customers go after they approve or decline.' })}
    {field('websiteUrl', 'Website', { max: 2048, url: true })}
    {field('discordUrl', 'Discord invite', { max: 2048, url: true })}
    {field('sourceUrl', 'Source code', { max: 2048, url: true })}
    {field('supportContact', 'Support contact', { max: 255, required: true, hint: 'How customers reach you.' })}
    {field('discordHandle', 'Your Discord username', { max: 64, required: true })}
    {field('backupContact', 'Backup contact', { max: 255, required: true, hint: 'Who staff contact if they cannot reach you.' })}
    {field('hostingProvider', 'Hosting provider', { max: 128, required: true })}
    <Feedback error={error} note={note} />
    <div className="da-actions">
      <button type="submit" className="btn btn-primary" disabled={pending}>{pending ? 'Saving…' : appId ? 'Save draft' : 'Register app'}</button>
      {saved && <span role="status" className="da-hint">Draft saved. Submit it for review when you are ready.</span>}
    </div>
  </form>;
}
