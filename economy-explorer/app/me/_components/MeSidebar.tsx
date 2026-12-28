'use client';
import type { SidebarGroup } from '@democracycraft/design-system/next';

import { usePathname } from 'next/navigation';
import type { ReactNode } from 'react';
import { SidebarLayout } from '@democracycraft/design-system/next';

const GROUPS: SidebarGroup[] = [
  { items: [
    { label: 'Overview', href: '/me' },
    { label: 'Transactions', href: '/me/transactions' },
    { label: 'Direct debits', href: '/me/direct-debits' },
    { label: 'Statements', href: '/me/statements' },
    { label: 'Taxes and fines', href: '/me/taxes' },
  ] },
  { label: 'More', items: [
    { label: 'Market', href: '/me/market' },
    { label: 'Firms', href: '/me/firms' },
    { label: 'Developer', href: '/me/developer' },
    { label: 'Connected apps', href: '/me/apps' },
  ] },
];

/** The workspace sidebar. A section stays current on its sub-pages (a statement month, a webhook). */
export function MeSidebar({ children, debits, pending, apps }: { children: ReactNode; debits?: boolean; pending?: number; apps?: boolean }) {
  const path = usePathname();
  const nav = GROUPS.map((g) => ({
    ...g,
    items: g.items.filter(i => (debits || i.href !== '/me/direct-debits') && (apps || i.href !== '/me/apps')).map((i) => ({ ...i,
      label: pending && i.href === '/me/direct-debits' ? `Direct debits (${pending})` : i.label,
      current: i.href === '/me' ? path === '/me' : path === i.href || path.startsWith(`${i.href}/`) })),
  }));
  return <SidebarLayout title="My finances" nav={nav}>{children}</SidebarLayout>;
}
