/**
 * The E2E role shim (`E2E_TEST_AUTH=1`) replaces sign-in with a cookie, so it
 * must never run next to production credentials. A process that has the shim on
 * and holds the admin API token, the recovery client secret or a database whose
 * name does not look like a test database refuses to start.
 */
export function assertE2eShimIsSafe(env: Record<string, string | undefined> = process.env): void {
  if (env.E2E_TEST_AUTH !== '1') return;
  const dbName = env.DB_NAME ?? '';
  const unsafe = [
    env.TREASURY_ADMIN_TOKEN ? 'TREASURY_ADMIN_TOKEN' : null,
    env.RECOVERY_KEYCLOAK_CLIENT_SECRET ? 'RECOVERY_KEYCLOAK_CLIENT_SECRET' : null,
    dbName && !/test/i.test(dbName) ? 'DB_NAME' : null,
  ].filter((name): name is string => name !== null);
  if (unsafe.length > 0) {
    throw new Error(`E2E_TEST_AUTH=1 is set together with ${unsafe.join(', ')}. The test sign-in shim must not run with production settings.`);
  }
}
