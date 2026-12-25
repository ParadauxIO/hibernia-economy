import { beforeEach, describe, expect, it, vi } from 'vitest';

const mocks = vi.hoisted(() => ({ getDocBySlug: vi.fn(), getViewer: vi.fn() }));
vi.mock('@/lib/docs', () => ({
  getAllDocSlugs: vi.fn(async () => []),
  getDocBySlug: mocks.getDocBySlug,
  isAdminDoc: (slug: string[]) => slug[0] === 'admin',
}));
vi.mock('@/lib/auth/viewer', () => ({ getViewer: mocks.getViewer }));
vi.mock('@/components/PrivacyGate', () => ({ PrivacyGate: () => null }));
vi.mock('@/components/docs/DocTopNote', () => ({ DocTopNote: () => null }));
vi.mock('@/components/docs/DocsToc', () => ({ DocsToc: () => null }));
const { default: DocPage, generateMetadata } = await import('@/app/docs/[...slug]/page');

const page = { title: 'Secret runbook', description: null, html: '<h1>x</h1>', headings: [] };
beforeEach(() => { vi.resetAllMocks(); mocks.getDocBySlug.mockResolvedValue(page); });

describe('admin documentation pages', () => {
  it('are not rendered for an anonymous or unprivileged viewer', async () => {
    for (const viewer of [{ anon: true, permissions: [] }, { anon: false, permissions: ['player.read'] }]) {
      mocks.getViewer.mockResolvedValue(viewer);
      await DocPage({ params: Promise.resolve({ slug: ['admin', 'roles'] }) });
    }
    expect(mocks.getDocBySlug).not.toHaveBeenCalled();
  });

  it('are rendered for a viewer with docs.admin.read', async () => {
    mocks.getViewer.mockResolvedValue({ anon: false, permissions: ['docs.admin.read'] });
    await DocPage({ params: Promise.resolve({ slug: ['admin', 'roles'] }) });
    expect(mocks.getDocBySlug).toHaveBeenCalledOnce();
  });

  it('keep their title out of the page metadata', async () => {
    const meta = await generateMetadata({ params: Promise.resolve({ slug: ['admin', 'roles'] }) });
    expect(JSON.stringify(meta)).not.toContain('Secret runbook');
    expect(mocks.getDocBySlug).not.toHaveBeenCalled();
  });
});
