'use client';

import { createContext, useContext } from 'react';

// The per-request Content-Security-Policy nonce (set in proxy.ts, read by the
// root layout), for client components that render an inline <style>.
const NonceContext = createContext<string | undefined>(undefined);

export const CspNonceProvider = NonceContext.Provider;

export function useCspNonce(): string | undefined {
  return useContext(NonceContext);
}
