import { ogCard } from '@/components/entity/OgCard';
import { brand } from '@/lib/metadata';
import { resolveTheme } from '@/lib/theme';
import { cardTarget, unfurlTarget } from '@/lib/unfurl';

export const dynamic = 'force-dynamic';

/**
 * Public, data-free unfurl card: the page's kind and its name from the URL,
 * nothing read from the ledger. The proxy serves it in place of a page's
 * live card once the day's anonymous card budget is spent.
 */
export async function GET(req: Request) {
  // Reached directly (?path=) or by the proxy's rewrite of an entity card URL,
  // where the handler still sees the original /…/opengraph-image request.
  const url = new URL(req.url);
  const path = url.searchParams.get('path');
  const target = path === null ? cardTarget(url.pathname) : unfurlTarget(path);
  const [id, theme] = [await brand(), await resolveTheme()];
  return ogCard({
    theme, server: id.name,
    eyebrow: target?.eyebrow ?? 'Economy Explorer',
    title: target?.title ?? `${id.name} economy`,
    subtitle: 'Sign in to view',
  });
}
