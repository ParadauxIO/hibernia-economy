import { describe, expect, it } from 'vitest';
import { readFileSync } from 'node:fs';
import matter from 'gray-matter';
import { MATTER_OPTIONS, getAllDocSlugs, getDeveloperTerms, getDocBySlug, getDocsTree } from '@/lib/docs';
import { TERMS_VERSION } from '@/lib/developerApps/terms';

describe('developer terms', () => {
  it('are not part of the public documentation', async () => {
    expect(await getDocBySlug(['developer-terms'])).toBeNull();
    expect((await getAllDocSlugs()).map((s) => s.join('/'))).not.toContain('developer-terms');
    expect(JSON.stringify(await getDocsTree())).not.toContain('developer-terms');
  });
  it('render for the gated page, marked as a draft, at the version submissions accept', async () => {
    const doc = await getDeveloperTerms();
    expect(doc?.html).toContain('Draft.');
    expect(matter(readFileSync('docs/developer-terms.md', 'utf8'), MATTER_OPTIONS).data.version).toBe(TERMS_VERSION);
  });
});
