// A throwaway userdata folder in the shape EssentialsX 2.21 and 2.22 write.
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

export const ADA = '11111111-1111-4111-8111-111111111111';
export const BRAM = '22222222-2222-4222-8222-222222222222';
export const CLEO = '33333333-3333-4333-8333-333333333333';
export const DIRK = '44444444-4444-4444-8444-444444444444';
export const BEDROCK = '00000000-0000-0000-0009-01f2e3d4c5b6';
export const TOWN = '55555555-5555-3555-8555-555555555555';

/** One userdata file. The mail holds a line that looks like a balance, which only a real YAML parser ignores. */
export function userFile({ name, money, login = 1_790_000_000_000, extra = '' }) {
  return `${money === undefined ? '' : `money: '${money}'\n`}homes:
  base:
    world: 2f0e5a4c-0000-4000-8000-000000000000
    x: 12.5
mail:
- read: false
  message: |-
    money: '999999'
    last-account-name: Liar
ip-address: 192.0.2.1
timestamps:
  login: ${login}
  logout: ${login + 60_000}
${name === undefined ? '' : `last-account-name: ${name}\n`}${extra}`;
}

/** Makes a folder from { uuid or file name: text } and returns its paths and a cleanup. */
export function folder(files) {
  const root = mkdtempSync(join(tmpdir(), 'economy-import-'));
  const userdata = join(root, 'userdata');
  mkdirSync(userdata);
  for (const [key, text] of Object.entries(files)) writeFileSync(join(userdata, key.includes('.') ? key : `${key}.yml`), text);
  return { root, userdata, out: join(root, 'snapshot.json'), remove: () => rmSync(root, { recursive: true }) };
}
