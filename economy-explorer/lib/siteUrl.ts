/** Public base URL for canonical/OG links — same resolution as robots/sitemap. */
export function siteUrl(): string {
  return (process.env.SITE_URL ?? process.env.AUTH_URL ?? 'http://localhost:3000').replace(/\/$/, '');
}
