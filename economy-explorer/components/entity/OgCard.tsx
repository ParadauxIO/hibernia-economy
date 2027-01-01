import { ImageResponse } from 'next/og';
import type { Theme } from '@/lib/themes';

// The link-unfurl card (spec §9.5): Discord and other chats show it when an
// explorer link is pasted. It carries only what any linked account sees on
// the page: names, types, balances, market and economy headlines. Crawlers
// get it without signing in, within the proxy's daily card budget
// (lib/unfurlBudget), as an invitation to sign in. Rendered without remote
// images so it never depends on a third party being up.

export const OG_SIZE = { width: 1200, height: 630 };

// Fixed per brand: an image can't read the CSS tokens. Chosen to match the
// dark theme's surface, text and accent for each server.
const PALETTE = {
  blue: { bg: '#0d1117', panel: '#161b22', fg: '#e6edf3', muted: '#8b949e', accent: '#4c8dff' },
  red: { bg: '#130d0d', panel: '#1d1414', fg: '#f3e6e6', muted: '#a39090', accent: '#e5484d' },
  yellow: { bg: '#12100b', panel: '#1d1910', fg: '#f4efe3', muted: '#a39a86', accent: '#ebb747' },
} as const satisfies Record<Theme, unknown>;

export interface OgCardProps {
  theme: Theme;
  server: string;
  /** "Business account · #1204" */
  eyebrow: string;
  title: string;
  subtitle?: string | null;
  /** Up to three headline figures, e.g. { label: 'Balance', value: '$84,210.55' }. */
  figures?: { label: string; value: string }[] | null;
}

export function ogCard({ theme, server, eyebrow, title, subtitle, figures }: OgCardProps): ImageResponse {
  const c = PALETTE[theme];
  const shown = (figures ?? []).slice(0, 3);
  const valueSize = shown.length > 1 ? 44 : 52;
  return new ImageResponse(
    <div style={{ width: '100%', height: '100%', display: 'flex', flexDirection: 'column', justifyContent: 'space-between', background: c.bg, color: c.fg, padding: 72, fontFamily: 'sans-serif' }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 16, fontSize: 30, color: c.muted }}>
        <div style={{ width: 18, height: 18, borderRadius: 9, background: c.accent }} />
        <span style={{ color: c.fg, fontWeight: 600 }}>{server}</span>
        <span>Economy Explorer</span>
      </div>
      <div style={{ display: 'flex', flexDirection: 'column', gap: 18 }}>
        <div style={{ fontSize: 32, color: c.accent }}>{eyebrow}</div>
        <div style={{ fontSize: title.length > 28 ? 64 : 84, fontWeight: 700, lineHeight: 1.05, letterSpacing: -1 }}>{title}</div>
        {subtitle ? <div style={{ fontSize: 34, color: c.muted }}>{subtitle}</div> : null}
      </div>
      <div style={{ display: 'flex', alignItems: 'flex-end', gap: 20 }}>
        {shown.map((f) => (
          <div key={f.label} style={{ display: 'flex', flexDirection: 'column', gap: 6, background: c.panel, borderRadius: 16, padding: '20px 28px' }}>
            <span style={{ fontSize: 26, color: c.muted }}>{f.label}</span>
            <span style={{ fontSize: valueSize, fontWeight: 700 }}>{f.value}</span>
          </div>
        ))}
      </div>
    </div>,
    OG_SIZE,
  );
}
