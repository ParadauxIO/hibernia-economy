import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import { LinkFix } from '@/app/admin/names/link-fix';

// The Fix cell of a "Link player to account" row on the names page (PAR-501):
// the way to the redirects tool, only while there is a redirect to add and only
// for a viewer who may open that tool.
describe('LinkFix', () => {
  it('links to the redirects tool when the player is not linked and the viewer may open it', () => {
    render(<LinkFix linked={false} canOpenRedirects />);
    expect(screen.getByRole('link', { name: 'Add a redirect' })).toHaveAttribute('href', '/admin/account-redirects');
    expect(screen.queryByText('Not fixable here yet')).toBeNull();
  });

  it('shows no link to a viewer who may not open the redirects tool', () => {
    render(<LinkFix linked={false} canOpenRedirects={false} />);
    expect(screen.getByText('Not fixable here yet')).toBeInTheDocument();
    expect(screen.queryByRole('link')).toBeNull();
  });

  it('offers nothing to add once the player is linked', () => {
    render(<LinkFix linked canOpenRedirects />);
    expect(screen.getByText('Not fixable here yet')).toBeInTheDocument();
    expect(screen.queryByRole('link')).toBeNull();
  });
});
