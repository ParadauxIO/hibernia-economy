// The server action only exposes these fixed messages, never provider response bodies.
export const recoveryErrors = {
  missing: 'Your saved link needs repair. Please contact staff before trying again.',
  disabled: 'Recovery is disabled for this account. Please contact staff.',
  unavailable: 'The login service is unavailable. Please start recovery again later.',
  rejected: 'The login service rejected the new password. Try a different password or contact staff.',
  uncertain: 'The password change could not be confirmed. Try logging in with your new password before starting recovery again.',
} as const;
