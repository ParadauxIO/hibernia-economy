'use client';

import { createContext, useContext, useState, type ReactNode } from 'react';

// The per-request Content-Security-Policy nonce (set in proxy.ts, read by the
// root layout), for client components that render an inline <style>.
const NonceContext = createContext<string | undefined>(undefined);

/**
 * Keeps the nonce the document was loaded with for as long as the page lives.
 * The browser enforces the policy it received with that first response, so the
 * nonce that a later router.refresh() or revalidated server action renders into
 * the layout (a fresh one per request) would not match it and the inline style
 * would be blocked.
 */
export function CspNonceProvider({ value, children }: { value: string | undefined; children: ReactNode }) {
  const [first] = useState(value);
  return <NonceContext.Provider value={first}>{children}</NonceContext.Provider>;
}

export function useCspNonce(): string | undefined {
  return useContext(NonceContext);
}
