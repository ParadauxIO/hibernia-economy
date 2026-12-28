import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Viewer } from '@/lib/auth/viewer';
import { getViewer } from '@/lib/auth/viewer';
import { PERMISSIONS, type Permission } from '@/lib/auth/policy';
import { adminToolsFor } from '@/lib/auth/admin';
import * as actions from '@/lib/actions/admin-apps';
import { getAppDetail, getAppsIndex, inRanges, versionsToCompare } from '@/lib/services/developerAppsAdmin';
import { canonicalAddress, getKeyTrace, searchActivity } from '@/lib/services/appTrace';
import type { VersionRow } from '@/lib/sql/developerAppsAdmin';

// Holding an apps.* permission is what proves the V79 tables exist, so nothing
// may query them for a viewer without it. Every SQL function and every REST
// write is replaced here, and a refusal must call none of them.
const boundary = vi.hoisted(() => {
  const functions = (names: string[]) => Object.fromEntries(names.map((name) => [name, vi.fn()]));
  return {
    staff: functions(['findAdminApp', 'findVersionContacts', 'listApps', 'listDeclaredAddresses', 'listDomains', 'listGrants',
      'listReviewQueue', 'listSuspensionHistory', 'listTermsAcceptances', 'listVersions']),
    activity: functions(['findAppsForSearch', 'findPlayerUuidByName', 'findTracedKey', 'listActivity', 'listAddressUsers',
      'listKeysOnSeveralAddresses', 'listSeenAddresses']),
    rest: functions(['decideAppVersion', 'suspendApp', 'resumeApp', 'setAddressExemption', 'clearAddressExemption']),
    audit: functions(['auditMutation', 'auditView']),
  };
});
vi.mock('@/lib/auth/viewer', () => ({ getViewer: vi.fn() }));
vi.mock('@/lib/sql/developerAppsAdmin', () => ({ ...boundary.staff, QUEUE_LIMIT: 100 }));
vi.mock('@/lib/sql/apiActivity', () => ({ ...boundary.activity, SEEN_LIMIT: 100 }));
vi.mock('@/lib/treasuryApps', () => boundary.rest);
vi.mock('@/lib/audit', () => boundary.audit);
vi.mock('@/lib/featureFlags', () => ({ isFeatureEnabled: async () => false }));
vi.mock('next/cache', () => ({ revalidatePath: vi.fn() }));

const uuid = '00000000-0000-0000-0000-00000000a1ce';
const APP = '11111111-2222-4333-8444-555555555555';
const viewer = (...permissions: Permission[]): Extract<Viewer, { anon: false }> => ({
  anon: false, linked: true, keycloakSub: 'staff', minecraftUuid: uuid, minecraftName: 'Alice',
  role: 'admin', capabilities: ['admin'], permissions,
});
const without = (permission: Permission) => viewer(...PERMISSIONS.filter((p) => p !== permission));

function untouched() {
  for (const group of Object.values(boundary)) for (const fn of Object.values(group)) expect(fn).not.toHaveBeenCalled();
}

beforeEach(() => vi.resetAllMocks());

describe('reads check the permission before any query', () => {
  it('the app list needs apps.review', async () => {
    await expect(getAppsIndex(without('apps.review'), {})).rejects.toThrow('Forbidden.');
    untouched();
  });
  it('an app needs one of apps.review, apps.suspend or apps.trace', async () => {
    const none = viewer(...PERMISSIONS.filter((p) => !['apps.review', 'apps.suspend', 'apps.trace'].includes(p)));
    await expect(getAppDetail(none, APP)).rejects.toThrow('Forbidden.');
    untouched();
  });
  it('the activity search needs apps.trace', async () => {
    await expect(searchActivity(without('apps.trace'), { type: 'ip', q: '198.51.100.7' })).rejects.toThrow('Forbidden.');
    untouched();
  });
  it('a key trace needs apps.trace and api_keys.read', async () => {
    await expect(getKeyTrace(without('apps.trace'), '1')).rejects.toThrow('Forbidden.');
    await expect(getKeyTrace(without('api_keys.read'), '1')).rejects.toThrow('Forbidden.');
    untouched();
  });
  it('a malformed app id reaches no query', async () => {
    expect(await getAppDetail(viewer('apps.review'), '../../x')).toBeNull();
    untouched();
  });
});

describe('the admin tools', () => {
  const tools = (permission: Permission) => adminToolsFor(viewer(permission)).map((t) => t.href);
  it('lists each app page for its own permission', () => {
    expect(tools('apps.review')).toEqual(['/admin/apps']);
    expect(tools('apps.trace')).toEqual(['/admin/apps/activity']);
    expect(tools('apps.suspend')).toEqual([]);
    expect(tools('apps.preview')).toEqual([]);
  });
});

describe('actions refuse what they should not change', () => {
  const app = { appId: 1, publicId: APP, status: 'ACTIVE', responsibleUuid: '00000000-0000-0000-0000-000000000b0b', addressExemptReason: null };
  beforeEach(() => {
    vi.mocked(getViewer).mockResolvedValue(viewer('apps.review', 'apps.suspend'));
    boundary.staff.findAdminApp!.mockResolvedValue(app);
    boundary.staff.listVersions!.mockResolvedValue([{ versionId: 4, state: 'SUBMITTED', name: 'Shop bot' }]);
  });

  it('a reviewer cannot decide their own app', async () => {
    boundary.staff.findAdminApp!.mockResolvedValue({ ...app, responsibleUuid: uuid.toUpperCase() });
    expect(await actions.decideAppVersionAction(APP, 4, 'APPROVE', '')).toEqual({ ok: false, error: 'You cannot review your own app.' });
    expect(boundary.rest.decideAppVersion).not.toHaveBeenCalled();
  });

  it('rejecting or asking for changes needs a note, approving does not', async () => {
    for (const decision of ['REJECT', 'REQUEST_CHANGES'] as const) {
      expect((await actions.decideAppVersionAction(APP, 4, decision, '   ')).ok).toBe(false);
    }
    expect(boundary.rest.decideAppVersion).not.toHaveBeenCalled();
    expect((await actions.decideAppVersionAction(APP, 4, 'APPROVE', '')).ok).toBe(true);
    expect(boundary.rest.decideAppVersion).toHaveBeenCalledWith(APP, 4, { decision: 'APPROVE' });
  });

  it('records the decision with its note', async () => {
    await actions.decideAppVersionAction(APP, 4, 'REJECT', ' Too broad ');
    expect(boundary.audit.auditMutation).toHaveBeenCalledWith(expect.anything(), expect.objectContaining({
      action: 'developer_app.review', targetType: 'developer_app', targetId: APP,
      after: { versionId: 4, decision: 'REJECT', note: 'Too broad' },
    }));
  });

  it('refuses a version that is no longer submitted, an unknown decision and over-long text', async () => {
    boundary.staff.listVersions!.mockResolvedValue([{ versionId: 4, state: 'APPROVED', name: 'Shop bot' }]);
    expect((await actions.decideAppVersionAction(APP, 4, 'APPROVE', '')).ok).toBe(false);
    expect((await actions.decideAppVersionAction(APP, 4, 'DELETE' as never, 'x')).ok).toBe(false);
    expect((await actions.decideAppVersionAction(APP, 4, 'REJECT', 'x'.repeat(1001))).ok).toBe(false);
    expect((await actions.suspendAppAction(APP, 'x'.repeat(501))).ok).toBe(false);
    expect((await actions.suspendAppAction(APP, ' ')).ok).toBe(false);
    expect(boundary.rest.decideAppVersion).not.toHaveBeenCalled();
    expect(boundary.rest.suspendApp).not.toHaveBeenCalled();
  });

  it('records nothing when REST refuses the change', async () => {
    boundary.rest.suspendApp!.mockRejectedValue(Object.assign(new Error('Already suspended.'), { name: 'TreasuryApiError' }));
    expect(await actions.suspendAppAction(APP, 'abuse')).toEqual({ ok: false, error: 'Already suspended.' });
    expect(boundary.audit.auditMutation).not.toHaveBeenCalled();
  });
});

describe('helpers', () => {
  it.each([
    ['198.51.100.7', '198.51.100.7'],
    ['2001:0DB8:0:0:0:0:0:5', '2001:db8::5'],
    ['2001:db8:0:1:0:0:0:1', '2001:db8:0:1::1'],
    ['2001:db8:0:1:1:1:1:1', '2001:db8:0:1:1:1:1:1'],
    ['::ffff:198.51.100.7', '198.51.100.7'],
    ['::FFFF:c633:6407', '198.51.100.7'],
    ['fe80::1%eth0', null],
    ['10.0.0', null],
  ])('searches %s as REST stores it', (typed, stored) => {
    expect(canonicalAddress(typed)).toBe(stored);
  });
  it('says whether an address is in a declared range', () => {
    expect(inRanges('198.51.100.7', ['198.51.100.0/24'])).toBe(true);
    expect(inRanges('198.51.101.7', ['198.51.100.0/24'])).toBe(false);
    expect(inRanges('2001:db8:1::5', ['2001:db8:1::/48'])).toBe(true);
    expect(inRanges('2001:db8:2::5', ['2001:db8:1::/48', 'junk', '1.2.3.4'])).toBe(false);
    expect(inRanges('not an address', ['198.51.100.0/24'])).toBe(false);
  });
  it('compares the submitted version with the approved one, or with the newest when nothing is', () => {
    const v = (versionId: number, state: string) => ({ versionId, state }) as VersionRow;
    expect(versionsToCompare([v(2, 'SUBMITTED'), v(1, 'APPROVED')], 1)).toMatchObject({ pending: { versionId: 2 }, current: { versionId: 1 } });
    expect(versionsToCompare([v(2, 'SUBMITTED')], null)).toMatchObject({ pending: { versionId: 2 }, current: null });
    expect(versionsToCompare([v(3, 'DRAFT')], null)).toMatchObject({ pending: null, current: { versionId: 3 } });
  });
});
