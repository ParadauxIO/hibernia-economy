import { describe, expect, it } from 'vitest';
import { readFileSync } from 'node:fs';
import matter from 'gray-matter';
import { MATTER_OPTIONS, getAllDocSlugs, getDocBySlug, getDocsTree, getGatedDoc } from '@/lib/docs';
import { TERMS_VERSION } from '@/lib/developerApps/terms';

describe('gated developer documents', () => {
  it.each(['developer-terms', 'developer-apps'] as const)('keep %s out of the public documentation', async (slug) => {
    expect(await getDocBySlug([slug])).toBeNull();
    expect((await getAllDocSlugs()).map((s) => s.join('/'))).not.toContain(slug);
    expect(JSON.stringify(await getDocsTree())).not.toContain(`/docs/${slug}`);
    expect((await getGatedDoc(slug))?.html).toBeTruthy();
  });
  it('render the terms for the gated page, marked as a draft, at the version submissions accept', async () => {
    const doc = await getGatedDoc('developer-terms');
    expect(doc?.html).toContain('Draft.');
    expect(matter(readFileSync('docs/developer-terms.md', 'utf8'), MATTER_OPTIONS).data.version).toBe(TERMS_VERSION);
  });
});
