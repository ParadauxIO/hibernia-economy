// The three things an app can be granted, in the words the customer approves.
// Pure: shared by server pages and client forms.

export const APP_PERMISSIONS = ['balance.read', 'transactions.read', 'payments.create'] as const;
export type AppPermissionName = (typeof APP_PERMISSIONS)[number];

export const APP_PERMISSION_TEXT: Record<AppPermissionName, { label: string; plain: string }> = {
  'balance.read': { label: 'Balance', plain: 'See the balance of this account.' },
  'transactions.read': { label: 'Transactions', plain: 'See the transaction history of this account.' },
  'payments.create': { label: 'Payments', plain: 'Pay money out of this account, up to the limits you set.' },
};

export function permissionText(value: string) {
  return (APP_PERMISSION_TEXT as Record<string, { label: string; plain: string } | undefined>)[value]
    ?? { label: value, plain: value };
}
