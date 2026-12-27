import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import { CspNonceProvider, useCspNonce } from '@/components/CspNonce';

function Probe() {
  return <span data-testid="nonce">{useCspNonce() ?? 'none'}</span>;
}

describe('CspNonceProvider', () => {
  it('hands the nonce to client components', () => {
    render(<CspNonceProvider value="first"><Probe /></CspNonceProvider>);
    expect(screen.getByTestId('nonce').textContent).toBe('first');
  });

  it('keeps the first nonce when the layout re-renders with a new one after a refresh', () => {
    const { rerender } = render(<CspNonceProvider value="first"><Probe /></CspNonceProvider>);
    rerender(<CspNonceProvider value="second"><Probe /></CspNonceProvider>);
    expect(screen.getByTestId('nonce').textContent).toBe('first');
  });

  it('stays without a nonce when the page was loaded without one', () => {
    const { rerender } = render(<CspNonceProvider value={undefined}><Probe /></CspNonceProvider>);
    rerender(<CspNonceProvider value="later"><Probe /></CspNonceProvider>);
    expect(screen.getByTestId('nonce').textContent).toBe('none');
  });
});
