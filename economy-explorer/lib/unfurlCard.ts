import 'server-only';
import { ogCard, type OgCardProps } from '@/components/entity/OgCard';
import { brand } from '@/lib/metadata';
import { resolveTheme } from '@/lib/theme';

type Figures = Pick<OgCardProps, 'subtitle' | 'figures'>;

/**
 * Draw a page's unfurl card. The figures are loaded separately so a failed
 * query still yields a card with the page's name rather than a broken image.
 */
export async function drawCard(base: Pick<OgCardProps, 'eyebrow' | 'title'>, load: () => Promise<Figures>) {
  const [id, theme] = [await brand(), await resolveTheme()];
  let figures: Figures = {};
  try {
    figures = await load();
  } catch (e) {
    console.warn('[unfurl-card]', base.title, e instanceof Error ? e.message : e);
  }
  return ogCard({ theme, server: id.name, ...base, ...figures });
}

export const count = (n: number) => n.toLocaleString('en-US');
export const pct = (n: number | null) => (n === null ? '—' : `${(n * 100).toFixed(1)}%`);
