import { expect, type BrowserContext, type Page } from '@playwright/test';
import { encode } from 'next-auth/jwt';
import mysql, { type Connection, type RowDataPacket } from 'mysql2/promise';

// Shared by the live-server specs. The runner owns the database; nothing here resets it.

export const bin = (uuid: string) => Buffer.from(uuid.replaceAll('-', ''), 'hex');

export function openDb(): Promise<Connection> {
  return mysql.createConnection({
    host: process.env.DB_HOST!, port: Number(process.env.DB_PORT), database: process.env.DB_NAME!,
    user: process.env.DB_USERNAME!, password: process.env.DB_PASSWORD!,
  });
}

export async function rows(db: Connection, sql: string, values: unknown[] = []): Promise<RowDataPacket[]> {
  const [result] = await db.query<RowDataPacket[]>(sql, values);
  return result;
}

/**
 * Signs a context in as a real game player: a signed Auth.js session, and the
 * link an in-game `/treasuryapi ui link` would have left behind.
 */
export async function signIn(context: BrowserContext, uuid: string, name: string) {
  const sub = `live-${uuid}`;
  const db = await openDb();
  try {
    await db.execute(`INSERT INTO explorer_identity (keycloak_sub, player_uuid_bin, minecraft_name) VALUES (?, ?, ?)
      ON DUPLICATE KEY UPDATE keycloak_sub = keycloak_sub`, [sub, bin(uuid), name]);
  } finally {
    await db.end();
  }
  const cookie = 'authjs.session-token';
  const token = await encode({ secret: process.env.E2E_AUTH_SECRET!, salt: cookie, maxAge: 3600,
    token: { identityVersion: 1, sub, minecraftUuid: uuid, minecraftName: name } });
  await context.clearCookies({ name: cookie });
  await context.addCookies([{ name: cookie, value: token, url: process.env.E2E_BASE_URL!,
    httpOnly: true, sameSite: 'Lax' }]);
}

/** Records page errors and same-origin 5xx answers on every page of a context. */
export function watch(context: BrowserContext, errors: string[]) {
  context.on('weberror', error => errors.push(`page error: ${error.error().message}`));
  context.on('response', response => {
    if (response.url().startsWith(process.env.E2E_BASE_URL!) && response.status() >= 500) {
      errors.push(`HTTP ${response.status()} ${new URL(response.url()).pathname}`);
    }
  });
}

export async function expectNoSidewaysScroll(page: Page) {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
  expect(overflow, `sideways scroll on ${new URL(page.url()).pathname}`).toBeLessThanOrEqual(1);
}
