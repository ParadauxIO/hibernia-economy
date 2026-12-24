import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import { LinkState } from '@/app/admin/names/link-state';

// Beside "Link player to account" on the names page (PAR-501): the state of the
// redirect, and the way to the redirects tool only for a viewer who may open it.
describe('LinkState', () => {
  it('links to the redirects tool when the player is not linked and the viewer may open it', () => {
    render(<LinkState linked={false} canOpenRedirects />);
    expect(screen.getByText(/Not linked yet/)).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Add a redirect' })).toHaveAttribute('href', '/admin/account-redirects');
  });

  it('shows no link to a viewer who may not open the redirects tool', () => {
    render(<LinkState linked={false} canOpenRedirects={false} />);
    expect(screen.getByText(/Not linked yet/)).toBeInTheDocument();
    expect(screen.queryByRole('link')).toBeNull();
  });

  it('offers nothing to add once the player is linked', () => {
    render(<LinkState linked canOpenRedirects />);
    expect(screen.getByText(/Already linked/)).toBeInTheDocument();
    expect(screen.queryByText(/Not linked yet/)).toBeNull();
    expect(screen.queryByRole('link')).toBeNull();
  });
});
