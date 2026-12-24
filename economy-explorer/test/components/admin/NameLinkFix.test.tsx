import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import { LinkFix } from '@/app/admin/names/link-fix';

// The Fix cell of a names page row with no firm to rename or release (PAR-501).
// On a "Link player to account" row it is the way to the redirects tool, only
// while there is a redirect to add and only for a viewer who may open that tool.
//
// This is where the link is covered. An end-to-end test of it would have to add
// a government account to the database every e2e spec shares, and other specs
// compare exact lists of those accounts (see test/e2e/admin-names.spec.ts).
describe('LinkFix', () => {
  it('links to the redirects tool when the player is not linked and the viewer may open it', () => {
    render(<LinkFix action="link-identity" linked={false} canOpenRedirects />);
    expect(screen.getByRole('link', { name: 'Add a redirect' })).toHaveAttribute('href', '/admin/account-redirects');
    expect(screen.queryByText('Not fixable here yet')).toBeNull();
  });

  it('shows no link to a viewer who may not open the redirects tool', () => {
    render(<LinkFix action="link-identity" linked={false} canOpenRedirects={false} />);
    expect(screen.getByText('Not fixable here yet')).toBeInTheDocument();
    expect(screen.queryByRole('link')).toBeNull();
  });

  it('offers nothing to add once the player is linked', () => {
    render(<LinkFix action="link-identity" linked canOpenRedirects />);
    expect(screen.getByText('Not fixable here yet')).toBeInTheDocument();
    expect(screen.queryByRole('link')).toBeNull();
  });

  it('offers no redirect on a row that staff have to review, linked or not', () => {
    for (const linked of [false, true, null]) {
      const { unmount } = render(<LinkFix action="review" linked={linked} canOpenRedirects />);
      expect(screen.getByText('Not fixable here yet')).toBeInTheDocument();
      expect(screen.queryByRole('link')).toBeNull();
      unmount();
    }
  });
});
