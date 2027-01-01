'use client';
// Progressive enhancement for the API guide: the docs are statically generated
// and server-neutral, so the Swagger links for every server are rendered in the
// markdown. On the client we detect which server this Explorer belongs to (from
// the hostname) and emphasise the matching link, dim the others, and tag it
// "your server". On an unrecognised host (e.g. a dev domain) we leave them as-is.

import { usePathname } from 'next/navigation';
import { useEffect } from 'react';

const TENANTS = ['democracycraft', 'statecraft', 'businesscraft'];

function tenantFromHost(host: string): string | null {
  const h = host.toLowerCase();
  return TENANTS.find((tenant) => h.includes(tenant)) ?? null;
}

export function ApiServerHint() {
  const path = usePathname();
  useEffect(() => {
    const tenant = tenantFromHost(window.location.hostname);
    if (!tenant) return;
    const links = Array.from(
      document.querySelectorAll<HTMLAnchorElement>('.doc-prose a[href*="swagger-ui"]'),
    );
    const badges: HTMLElement[] = [];
    for (const a of links) {
      const isCurrent = a.href.toLowerCase().includes(tenant);
      a.classList.add(isCurrent ? 'api-link-current' : 'api-link-other');
      if (isCurrent && !a.dataset.apiBadged) {
        a.dataset.apiBadged = '1';
        const badge = document.createElement('span');
        badge.className = 'api-link-badge';
        badge.textContent = 'your server';
        a.after(badge);
        badges.push(badge);
      }
    }
    return () => {
      badges.forEach((b) => b.remove());
      links.forEach((a) => {
        a.classList.remove('api-link-current', 'api-link-other');
        delete a.dataset.apiBadged;
      });
    };
  }, [path]);
  return null;
}
