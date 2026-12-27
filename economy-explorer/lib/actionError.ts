/**
 * The message a server action may show for a failure. Errors the action raised
 * itself, the Treasury API's own messages and permission errors pass through.
 * Errors from the database driver or the network stack carry SQL text, table
 * names or addresses, so they become `fallback` and the detail goes to the log.
 */
export function actionError(error: unknown, fallback = 'Request failed. Try again later.'): string {
  if (!(error instanceof Error)) return fallback;
  if (isInfrastructureError(error)) {
    console.error('[action] request failed:', error);
    return fallback;
  }
  return error.message || fallback;
}

function isInfrastructureError(error: Error): boolean {
  // Its message is written for people, and its cause is the database error it wraps.
  if (error.name === 'AuditWriteError') return false;
  // The API client's own errors have an application `code` and a message meant for people.
  if (error.name === 'TreasuryApiError') return false;
  const e = error as Error & { code?: unknown; errno?: unknown; sqlState?: unknown; sqlMessage?: unknown; cause?: unknown };
  if (typeof e.sqlMessage === 'string' || typeof e.sqlState === 'string' || typeof e.errno === 'number') return true;
  if (typeof e.code === 'string' && /^(ER_|PROTOCOL_|E[A-Z0-9_]+$|UND_ERR)/.test(e.code)) return true;
  if (e.name === 'TypeError' && /^fetch failed/.test(error.message)) return true;
  return e.cause instanceof Error && e.cause !== error && isInfrastructureError(e.cause);
}
