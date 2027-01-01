import { serverIdentity } from '@/lib/serverIdentity';
import type { Theme } from '@/lib/themes';

// Link unfurls for signed-in pages. Chat crawlers (Discordbot, Slackbot...)
// can't sign in, so the proxy answers them with a bare page of Open Graph tags
// instead of the /access redirect: a teaser that invites them to sign in. The
// tags carry no economy data as text (every string comes from the pasted URL);
// the figures a linked account would see (balances, account types, prices,
// economy headlines) are drawn on the card image, whose anonymous renders are
// capped by lib/unfurlBudget so the cards can't be harvested in bulk.

/** Chat and social link-preview crawlers. Routing only, not a security check: spoofing it gains nothing the URL didn't already say. */
const UNFURL_AGENT = /Discordbot|Slackbot|Twitterbot|facebookexternalhit|TelegramBot|WhatsApp|LinkedInBot|SkypeUriPreview|Mastodon|redditbot|Embedly|Iframely|vkShare|Pinterestbot|Applebot|Google-PageRenderer|Synapse|matrix/i;

export function isUnfurlAgent(userAgent: string | null): boolean {
  return !!userAgent && UNFURL_AGENT.test(userAgent);
}

/** Crawler family for metric labels: the matched name, lowercased, or "other". Bounded by the list above. */
export function unfurlAgent(userAgent: string | null): string {
  return (userAgent && UNFURL_AGENT.exec(userAgent)?.[0].toLowerCase()) || 'other';
}

export interface UnfurlTarget {
  /** Canonical page path, e.g. "/players/Alice". */
  path: string;
  /** Metric label: player, firm, account, item, or the page's own slug ("market", "economy-wealth"). */
  kind: string;
  /** "Player", "Firm", "Market"... */
  eyebrow: string;
  title: string;
  /** The page's generated card (its opengraph-image), with live figures. */
  card: string;
}

/** Pages every linked account can see. Permission- or membership-gated pages are deliberately absent. */
const STATIC_PAGES: Record<string, string> = {
  '/market': 'Market',
  '/market/activity': 'Market activity',
  '/chestshop': 'Items',
  '/chestshop/shops': 'Find shops',
  '/economy/wealth': 'Wealth',
  '/economy/taxation': 'Taxation',
  '/money-flow': 'Money flow',
};

const ENTITY = /^\/(players|firms|accounts|chestshop\/items)\/([^/]+)$/;
const PLAYER = /^[A-Za-z0-9_]{1,16}$|^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const ITEM = /^[A-Za-z0-9_:.#-]{1,64}$/;

function decode(segment: string): string | null {
  try {
    const value = decodeURIComponent(segment).trim();
    // Firm names are free text; keep the title short and printable.
    return value && value.length <= 64 && !/[\p{Cc}\p{Cf}]/u.test(value) ? value : null;
  } catch {
    return null;
  }
}

/** Same rule as itemLabel without an identity row: "minecraft:oak_log" → "Oak Log". */
function itemTitle(key: string): string {
  return key.replace(/^minecraft:/, '').replace(/[_:]+/g, ' ').toLowerCase().replace(/\b\w/g, (c) => c.toUpperCase());
}

/** What a crawler may be told about a signed-in page, derived from its path alone. Null: no unfurl. */
export function unfurlTarget(pathname: string): UnfurlTarget | null {
  const path = pathname.length > 1 ? pathname.replace(/\/$/, '') : pathname;
  const card = `${path}/opengraph-image`;
  if (STATIC_PAGES[path]) return { path, kind: path.slice(1).replaceAll('/', '-'), eyebrow: 'Economy', title: STATIC_PAGES[path]!, card };
  const match = ENTITY.exec(path);
  if (!match) return null;
  const [, kind, segment] = match;
  const value = decode(segment!);
  if (value === null) return null;
  switch (kind) {
    case 'players':
      return PLAYER.test(value) ? { path, kind: 'player', eyebrow: 'Player', title: value, card } : null;
    case 'firms':
      return { path, kind: 'firm', eyebrow: 'Firm', title: value, card };
    case 'accounts':
      return /^[1-9]\d{0,9}$/.test(value) ? { path, kind: 'account', eyebrow: 'Account', title: `Account #${value}`, card } : null;
    default:
      return ITEM.test(value) ? { path, kind: 'item', eyebrow: 'Item', title: itemTitle(value), card } : null;
  }
}

/** The page behind a card URL ("/players/Alice/opengraph-image" → its target), if it unfurls. */
export function cardTarget(pathname: string): UnfurlTarget | null {
  if (!pathname.endsWith('/opengraph-image')) return null;
  const target = unfurlTarget(pathname.slice(0, -'/opengraph-image'.length));
  return target?.card === pathname ? target : null;
}

/** Data-free card for a page, served once the day's card budget is spent. */
export function fallbackCardUrl(path: string): string {
  return `/unfurl/card?path=${encodeURIComponent(path)}`;
}

const escape = (s: string) => s.replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`);

/** The stripe Discord draws beside the card. */
const STRIPE: Record<Theme, string> = { blue: '#4c8dff', red: '#e5484d', yellow: '#ebb747' };

/** A head-only page of Open Graph tags for a crawler. Every string is from the URL or the brand. */
export function unfurlHtml(target: UnfurlTarget, base: string, theme: Theme): string {
  const id = serverIdentity(theme);
  const site = `${id.name} Economy Explorer`;
  const title = `${target.title} · ${target.eyebrow}`;
  const image = base + target.card;
  const tags: [string, string, string][] = [
    ['property', 'og:site_name', site],
    ['property', 'og:type', 'website'],
    ['property', 'og:title', title],
    ['property', 'og:description', `Sign in to view on the ${site}.`],
    ['property', 'og:url', base + target.path],
    ['property', 'og:image', image],
    ['property', 'og:image:width', '1200'],
    ['property', 'og:image:height', '630'],
    ['property', 'og:image:alt', `${title} card`],
    ['name', 'twitter:card', 'summary_large_image'],
    ['name', 'theme-color', STRIPE[theme]],
    ['name', 'robots', 'noindex, nofollow'],
  ];
  const meta = tags.map(([attr, key, value]) => `<meta ${attr}="${key}" content="${escape(value)}">`).join('');
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><title>${escape(`${title} · ${site}`)}</title>${meta}</head><body></body></html>`;
}
