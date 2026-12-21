import mysql from 'mysql2/promise';
import { testDbOptions } from '../integration/db';

// Signed session fixtures must have the same durable proof as an in-game link.
export async function seedLink(sub: string, uuid: string, name = 'TestPlayer') {
  if (!/test/i.test(process.env.DB_NAME ?? '')) throw new Error('Disposable test database required');
  const db = await mysql.createConnection(testDbOptions());
  try {
    await db.execute('INSERT INTO explorer_identity (keycloak_sub, player_uuid_bin, minecraft_name) VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE keycloak_sub=keycloak_sub',
      [sub, Buffer.from(uuid.replaceAll('-', ''), 'hex'), name]);
    const [links] = await db.execute<mysql.RowDataPacket[]>('SELECT 1 FROM explorer_identity WHERE keycloak_sub=? AND player_uuid_bin=?',
      [sub, Buffer.from(uuid.replaceAll('-', ''), 'hex')]);
    if (links.length !== 1) throw new Error('Conflicting test identity');
  } finally {
    await db.end();
  }
}
