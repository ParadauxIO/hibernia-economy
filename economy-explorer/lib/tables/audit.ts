import { defineTable, type TableState } from './core';

/**
 * Every action explorer_audit records (V44 backfills older rows to these).
 * URL values can't contain dots, so `value` is the action with `.` → `-`;
 * lib/sql/audit.ts maps it back.
 */
export const AUDIT_ACTIONS = [
  { action: 'feature_flag.update', label: 'Feature flag: enable or disable' },
  { action: 'view', label: 'Viewed' },
  { action: 'relationship.read', label: 'Read through a relationship' },
  { action: 'account.transfer', label: 'Account: transfer' },
  { action: 'account.rename', label: 'Account: rename' },
  { action: 'account.owner.change', label: 'Account: change owner' },
  { action: 'account.archive', label: 'Account: archive' },
  { action: 'account.unarchive', label: 'Account: unarchive' },
  { action: 'account_redirect.create', label: 'Account redirect: add' },
  { action: 'account_redirect.update', label: 'Account redirect: change' },
  { action: 'account_redirect.delete', label: 'Account redirect: remove' },
  { action: 'player.name.retire', label: 'Player name: retire' },
  { action: 'firm.owner.change', label: 'Firm: change proprietor' },
  { action: 'firm.name.release', label: 'Firm: release name' },
  { action: 'firm.tax.update', label: 'Firm: change tax exemption' },
  { action: 'firm.accounts.sync', label: 'Firm: sync account access' },
  { action: 'firm.rename', label: 'Firm: rename' },
  { action: 'firm.details.update', label: 'Firm: update details' },
  { action: 'firm.disband', label: 'Firm: disband' },
  { action: 'api_key.revoke', label: 'API key: revoke' },
  { action: 'api_key.rotate', label: 'API key: rotate' },
  { action: 'api_key.limits', label: 'API key: spending limits' },
  { action: 'direct_debit.update', label: 'Direct debit: change status' },
  { action: 'rate_limit.update', label: 'Rate limit: change' },
  { action: 'api_key.issue', label: 'API key: issue' },
  { action: 'api_key.reissue', label: 'API key: reissue' },
  { action: 'api_key.label', label: 'API key: rename' },
  { action: 'developer_app.create', label: 'Developer app: register' },
  { action: 'developer_app.update', label: 'Developer app: edit draft' },
  { action: 'developer_app.submit', label: 'Developer app: submit for review' },
  { action: 'developer_app.delete', label: 'Developer app: delete' },
  { action: 'developer_app.credential.create', label: 'Developer app: create credential' },
  { action: 'developer_app.credential.revoke', label: 'Developer app: revoke credential' },
  { action: 'developer_app.address.add', label: 'Developer app: add server address' },
  { action: 'developer_app.address.remove', label: 'Developer app: remove server address' },
  { action: 'developer_app.domain.add', label: 'Developer app: add domain' },
  { action: 'developer_app.domain.verify', label: 'Developer app: verify domain' },
  { action: 'developer_app.webhook.save', label: 'Developer app: save webhook' },
  { action: 'developer_app.webhook.secret.rotate', label: 'Developer app: rotate webhook secret' },
  { action: 'developer_app.webhook.delete', label: 'Developer app: delete webhook' },
  { action: 'developer_app.webhook.test', label: 'Developer app: test webhook' },
  { action: 'developer_app.review', label: 'Developer app: review decision' },
  { action: 'developer_app.suspend', label: 'Developer app: suspend' },
  { action: 'developer_app.resume', label: 'Developer app: resume' },
  { action: 'developer_app.address_exemption', label: 'Developer app: address exemption' },
  { action: 'app_grant.approve', label: 'App access: approve' },
  { action: 'app_grant.decline', label: 'App access: decline' },
  { action: 'app_grant.limits', label: 'App access: lower limits' },
  { action: 'app_grant.revoke', label: 'App access: revoke' },
  { action: 'webhook.create', label: 'Webhook: create' },
  { action: 'webhook.active', label: 'Webhook: pause or enable' },
  { action: 'webhook.url', label: 'Webhook: change URL' },
  { action: 'webhook.secret.rotate', label: 'Webhook: rotate secret' },
  { action: 'webhook.delete', label: 'Webhook: delete' },
  { action: 'group.update', label: 'Group: edit details' },
  { action: 'group.create', label: 'Group: create' },
  { action: 'group.delete', label: 'Group: delete' },
  { action: 'group.roles.update', label: 'Group: change roles' },
  { action: 'group.sync.update', label: 'Group: change LuckPerms source' },
  { action: 'group.source.update', label: 'Group: change firm or region source' },
  { action: 'group.member.add', label: 'Group: add member' },
  { action: 'group.member.remove', label: 'Group: remove member' },
  { action: 'role.create', label: 'Role: create' },
  { action: 'role.update', label: 'Role: change permissions' },
  { action: 'role.delete', label: 'Role: delete' },
  { action: 'role.assign', label: 'Role: assign' },
  { action: 'role.unassign', label: 'Role: remove assignment' },
  { action: 'export', label: 'Export' },
  { action: 'other', label: 'Other' },
] as const;

export type AuditAction = (typeof AUDIT_ACTIONS)[number]['action'];

export const actionValue = (action: string): string => action.replaceAll('.', '-');

export const AUDIT_TARGET_TYPES = [
  { value: 'feature_flag', label: 'Feature flag' },
  { value: 'direct_debit', label: 'Direct debit' },
  { value: 'account', label: 'Account' },
  { value: 'account_redirect', label: 'Account redirect' },
  { value: 'firm', label: 'Firm' },
  { value: 'player', label: 'Player' },
  { value: 'transaction', label: 'Transaction' },
  { value: 'chestshop', label: 'ChestShop' },
  { value: 'group', label: 'Group' },
  { value: 'role', label: 'Role' },
  { value: 'api_key', label: 'API key' },
  { value: 'webhook', label: 'Webhook' },
  { value: 'developer_app', label: 'Developer app' },
  { value: 'app_grant', label: 'App access' },
  { value: 'global', label: 'Page or list' },
] as const;

/** The admin audit log (`/admin/audit`). An unbounded feed, newest first, cursor-paged. */
export const auditTable = defineTable({
  id: 'audit',
  search: ['actorName', 'targetId', 'path'],
  searchPlaceholder: 'Search actor name, target id or path',
  filters: {
    actor: { label: 'Actor', kind: 'entity', entity: 'player', hint: 'Who did it' },
    action: { label: 'Action', kind: 'enum', options: AUDIT_ACTIONS.map((a) => ({ value: actionValue(a.action), label: a.label })) },
    target: { label: 'Target type', kind: 'enum', options: AUDIT_TARGET_TYPES },
    targetId: { label: 'Target id', kind: 'text', hint: 'Account number, firm id, player UUID…' },
    at: { label: 'Time', kind: 'date' },
  },
  sorts: { at: 'Time' },
  defaultSort: '-at',
  quick: [
    { label: 'Admin changes', f: ['action:in:account-transfer,account-rename,account-owner-change,account-archive,account-unarchive,account_redirect-create,account_redirect-update,account_redirect-delete,firm-rename,firm-details-update,firm-disband,api_key-revoke,api_key-rotate,api_key-limits,direct_debit-update,rate_limit-update'] },
    { label: 'Access changes', f: ['action:in:group-create,group-update,group-delete,group-roles-update,group-sync-update,group-source-update,group-member-add,group-member-remove,role-create,role-update,role-delete,role-assign,role-unassign'] },
    { label: 'Relationship reads', f: ['action:in:relationship-read'] },
    { label: 'Last 24 hours', f: ['at:gte:-1d'] },
  ],
  pagination: 'cursor',
  pageSize: 50,
  maxPageSize: 200,
  noun: { one: 'entry', many: 'entries' },
});

export type AuditTable = typeof auditTable;
export type AuditTableState = TableState<AuditTable>;
