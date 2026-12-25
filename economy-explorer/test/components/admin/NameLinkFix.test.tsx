import { describe, expect, it, vi } from 'vitest';
import { render, screen } from '@testing-library/react';
import { LinkFix, type RetireTarget } from '@/app/admin/names/link-fix';

vi.mock('next/navigation', () => import('../next-navigation'));
vi.mock('@/lib/actions/admin-names', () => ({ retirePlayerNameAction: vi.fn() }));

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

// Once the player is linked, the Fix cell offers the second step: retiring the
// player's name (PAR-501).
describe('LinkFix on a linked row', () => {
  const retire = (over: Partial<RetireTarget> = {}): RetireTarget => ({ key: 'government-player:203:p', name: 'Sheriff', accountId: 203, mayRetire: true, ...over });

  it('offers Retire player name to a viewer who may manage redirects', () => {
    render(<LinkFix action="link-identity" linked canOpenRedirects retire={retire()} notConfigured={null} />);
    expect(screen.getByRole('button', { name: 'Retire player name Sheriff' })).toHaveTextContent('Retire player name');
    expect(screen.queryByText('Not fixable here yet')).toBeNull();
    expect(screen.queryByRole('link')).toBeNull();
  });

  it('says which permission is missing instead of offering the button', () => {
    render(<LinkFix action="link-identity" linked canOpenRedirects retire={retire({ mayRetire: false })} notConfigured={null} />);
    expect(screen.getByText('Linked. Retiring the name needs the account_redirects.manage permission.')).toBeInTheDocument();
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('says so when the Treasury admin API is not configured here', () => {
    render(<LinkFix action="link-identity" linked canOpenRedirects retire={retire()} notConfigured="The Treasury admin API is not configured here." />);
    expect(screen.getByText('The Treasury admin API is not configured here.')).toBeInTheDocument();
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('puts the missing permission first when both apply', () => {
    render(<LinkFix action="link-identity" linked canOpenRedirects={false} retire={retire({ mayRetire: false })} notConfigured="The Treasury admin API is not configured here." />);
    expect(screen.getByText(/needs the account_redirects.manage permission/)).toBeInTheDocument();
    expect(screen.queryByText('The Treasury admin API is not configured here.')).toBeNull();
  });

  it('still offers the redirect link, not the button, while the player is not linked', () => {
    render(<LinkFix action="link-identity" linked={false} canOpenRedirects retire={retire()} notConfigured={null} />);
    expect(screen.getByRole('link', { name: 'Add a redirect' })).toBeInTheDocument();
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('offers no retire control on a row that staff have to review', () => {
    render(<LinkFix action="review" linked retire={retire()} canOpenRedirects notConfigured={null} />);
    expect(screen.getByText('Not fixable here yet')).toBeInTheDocument();
    expect(screen.queryByRole('button')).toBeNull();
  });
});
