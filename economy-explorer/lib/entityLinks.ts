// URLs for entity pages and their hover-card previews (spec §7, DS EntityLink).
// Pure and client-safe, so server pages and client tables build the same links.

import { looksLikeUuid } from '@/lib/format';

/** A player's profile. By name when known (canonical), else by UUID (the page redirects to the name). */
export function playerHref(name: string | null | undefined, uuid?: string | null) {
  const n = name && !looksLikeUuid(name) && !/^[0-9A-F]{32}$/i.test(name) ? name : null;
  return `/players/${encodeURIComponent(n ?? uuid ?? '')}` as const;
}

export function accountHref(id: number | string) {
  return `/accounts/${id}` as const;
}

export function firmHref(name: string) {
  return `/firms/${encodeURIComponent(name)}` as const;
}

/** The shape of a ChestShop item key (the canonical sign code) in a URL. */
export const ITEM_KEY_RE = /^[A-Za-z0-9_:.#-]{1,64}$/;

/** An item key from a URL segment, or null when it is malformed or not an item key. */
export function parseItemKey(raw: string): string | null {
  let key: string;
  try { key = decodeURIComponent(raw); } catch { return null; }
  return ITEM_KEY_RE.test(key) ? key : null;
}

export function itemHref(itemKey: string) {
  return `/chestshop/items/${encodeURIComponent(itemKey)}` as const;
}

export type PreviewKind = 'player' | 'account' | 'firm' | 'item';

/** The JSON endpoint behind an EntityLink's hover card (app/api/preview). */
export function previewHref(kind: PreviewKind, id: string | number): string {
  return `/api/preview/${kind}/${encodeURIComponent(String(id))}`;
}

/** A player's display name: their name, or a short UUID when the directory has none yet. */
export function playerName(name: string | null | undefined, uuid: string | null | undefined): string {
  if (name && !looksLikeUuid(name) && !/^[0-9A-F]{32}$/i.test(name)) return name;
  return uuid ? `${uuid.slice(0, 8)}…` : 'Unknown player';
}
