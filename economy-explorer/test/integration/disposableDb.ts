// Guard for the test helpers that DROP or truncate whatever DB_* points at (ADT-290).
// Fails closed: the database must be on this machine and its name must contain
// "test". An unset DB_NAME is refused; an unset DB_HOST means mysql2's default
// (localhost).

const LOOPBACK = /^(localhost|::1|\[::1\]|127(\.\d{1,3}){3})$/i;

/** Why the target is refused, or null when it may be dropped and reseeded. */
export function disposableDbRefusal(env: Record<string, string | undefined> = process.env): string | null {
  const host = (env.DB_HOST ?? '').trim() || 'localhost';
  const name = env.DB_NAME ?? '';
  if (!LOOPBACK.test(host)) return `DB_HOST "${host}" is not this machine`;
  if (!/test/i.test(name)) return `DB_NAME "${name}" does not contain "test"`;
  return null;
}

/** Throws unless DB_HOST/DB_NAME name a disposable database on this machine. */
export function assertDisposableDb(env: Record<string, string | undefined> = process.env): void {
  const reason = disposableDbRefusal(env);
  if (reason) throw new Error(`Refusing to touch a database that is not disposable: ${reason}.`);
}
