'use client';

import { createContext, useContext } from 'react';

// The tenant's currency symbol (CURRENCY_SYMBOL), set once by the root layout.
// Client components cannot read the server's environment, so without this they
// formatted every amount with "$" whatever the tenant's symbol was.
const CurrencyContext = createContext('$');

export const CurrencyProvider = CurrencyContext.Provider;

export function useCurrency(): string {
  return useContext(CurrencyContext);
}
