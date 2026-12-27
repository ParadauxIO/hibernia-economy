// Treasury Wrapped (PAR-654) as the staff page reads it. The stored `recap` is
// written by ops/wrapped and shown in game by Treasury (WrappedDialog); its
// format is documented at the top of ops/wrapped/lib/recap.mjs:
//
//   { "v": 1, "screens": [ { "title": "...", "lines": [ [ { "t": "text", "s": "hl" } ] ] } ] }
//
// Pure and client-safe. The text of every segment is shown as literal text,
// never as markup, exactly as Treasury inserts it.

export type SegmentStyle = 'hl' | 'money' | 'muted' | 'strong';
export interface RecapSegment { t: string; s?: SegmentStyle }
export interface RecapScreen { title: string; lines: RecapSegment[][] }
export interface Recap { v: number; screens: RecapScreen[] }

const STYLES: ReadonlySet<string> = new Set<SegmentStyle>(['hl', 'money', 'muted', 'strong']);

export const WRAPPED_PAGE_SIZE = 50;
export type WrappedSort = 'name' | 'built' | 'opened';

/** The editions the page offers: calendar years, as stored in SMALLINT UNSIGNED. */
export function parseEdition(value: string | undefined): number | null {
  if (!value || !/^\d{4}$/.test(value)) return null;
  return Number(value);
}

/**
 * The stored recap, or null when it is not a version 1 recap this page can
 * draw. An unknown style is drawn as plain text, as Treasury does.
 */
export function parseRecap(json: string | null | undefined): Recap | null {
  if (!json) return null;
  let raw: unknown;
  try { raw = JSON.parse(json); } catch { return null; }
  if (!raw || typeof raw !== 'object') return null;
  const { v, screens } = raw as { v?: unknown; screens?: unknown };
  if (v !== 1 || !Array.isArray(screens)) return null;
  const out: RecapScreen[] = [];
  for (const screen of screens) {
    if (!screen || typeof screen !== 'object') return null;
    const { title, lines } = screen as { title?: unknown; lines?: unknown };
    if (typeof title !== 'string' || !Array.isArray(lines)) return null;
    const drawn: RecapSegment[][] = [];
    for (const line of lines) {
      if (!Array.isArray(line)) return null;
      const segments: RecapSegment[] = [];
      for (const segment of line) {
        if (!segment || typeof segment !== 'object' || typeof (segment as { t?: unknown }).t !== 'string') return null;
        const { t, s } = segment as { t: string; s?: unknown };
        segments.push(typeof s === 'string' && STYLES.has(s) ? { t, s: s as SegmentStyle } : { t });
      }
      drawn.push(segments);
    }
    out.push({ title, lines: drawn });
  }
  return { v: 1, screens: out };
}

/** The persona is the title of the last screen. */
export function personaOf(recap: Recap | null): string | null {
  return recap?.screens.at(-1)?.title ?? null;
}

/** Parsed `facts` and `captions`, for the raw section only: staff read them as formatted JSON. */
export function prettyJson(json: string | null | undefined): string | null {
  if (!json) return null;
  try { return JSON.stringify(JSON.parse(json), null, 2); } catch { return json; }
}
