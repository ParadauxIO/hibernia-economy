// Reads an EssentialsX userdata folder: one <uuid>.yml per player.
//
// Nothing here writes to the folder. Nothing here guesses either: a file whose
// balance cannot be read is a problem to report, never a balance of zero.
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { fromExplorer } from './explorer-packages.mjs';
import { MAX_CENTS, parseAmount } from './money.mjs';

const USER_FILE = /^([0-9a-f]{8}-[0-9a-f]{4}-([0-9a-f])[0-9a-f]{3}-[0-9a-f]{4}-[0-9a-f]{12})\.yml$/i;
/** Printable ASCII that fits economy_players.current_name. Floodgate names start with a dot and may hold spaces. */
const NAME = /^[\x21-\x7e](?:[\x20-\x7e]{0,30}[\x21-\x7e])?$/;

/**
 * Every scalar stays text, so 12345678901234567.89 keeps its digits and a
 * player called 007 keeps their name. Tags this reader has no use for are
 * accepted and ignored, because plugins leave them in fields it never looks at.
 */
function yamlReader() {
  const yaml = fromExplorer('js-yaml');
  const anyTag = ['scalar', 'sequence', 'mapping'].flatMap((kind) => ['!', 'tag:yaml.org,2002:'].map(
    (prefix) => new yaml.Type(prefix, { kind, multi: true, construct: (data) => data })));
  const schema = yaml.FAILSAFE_SCHEMA.extend(anyTag);
  return (text) => yaml.load(text, { schema });
}

const textOf = (value) => (typeof value === 'string' && value.trim() !== '' && value !== '~' && value !== 'null' ? value.trim() : null);

/** Essentials stores milliseconds. Returns whole seconds, or null for never or nonsense. */
function seconds(value, now) {
  const text = textOf(value);
  if (!text || !/^\d{1,16}$/.test(text)) return null;
  const at = Math.floor(Number(text) / 1000);
  return at > 0 && at <= now + 86_400 ? at : null;
}

/**
 * @param text   the contents of one userdata file
 * @returns { problem } or { name, cents, exact, npc, baltopExempt, lastSeen }; cents is null when the file holds no balance
 */
export function parseUser(text, { parse = yamlReader(), uuidVersion = '4', now = Math.floor(Date.now() / 1000) } = {}) {
  let data;
  try {
    data = parse(text);
  } catch (error) {
    return { problem: `not valid YAML (${error.reason ?? 'unreadable'})` };
  }
  if (data === null || typeof data !== 'object' || Array.isArray(data)) return { problem: 'the file is empty or not a userdata file' };

  const money = textOf(data.money);
  if (data.money != null && typeof data.money !== 'string') return { problem: 'money is not a single value' };
  const amount = money === null ? null : parseAmount(money);
  if (money !== null && amount === null) return { problem: `money is not a number: ${JSON.stringify(money.slice(0, 40))}` };
  if (amount && (amount.cents > MAX_CENTS || amount.cents < -MAX_CENTS)) return { problem: 'money is larger than the ledger can hold' };

  const times = data.timestamps ?? {};
  const seen = [seconds(times.login, now), seconds(times.logout, now)].filter((at) => at !== null);
  return {
    name: textOf(data['last-account-name']),
    cents: amount?.cents ?? null,
    exact: amount?.exact ?? true,
    // Version 2 UUIDs belong to Citizens NPCs, which Essentials does not always mark.
    npc: textOf(data.npc) === 'true' || uuidVersion === '2',
    baltopExempt: textOf(data['baltop-exempt']) === 'true',
    lastSeen: seen.length ? Math.max(...seen) : null,
  };
}

/**
 * Reads the whole folder. Throws if it changes while being read, because that
 * means a server is still running on it.
 *
 * @param excluded  UUIDs to leave out without opening their files
 */
export function readUserdata(dir, { excluded = new Set(), now } = {}) {
  const parse = yamlReader();
  const users = [];
  const problems = [];
  const stamps = [];
  const ignored = [];
  const found = new Set();
  const list = () => readdirSync(dir).sort();
  const stamp = (path) => { const { mtimeMs, size } = statSync(path); return `${mtimeMs}:${size}`; };

  const files = list();
  for (const file of files) {
    const match = USER_FILE.exec(file);
    if (!match) { ignored.push(file); continue; }
    const uuid = match[1].toLowerCase();
    if (found.has(uuid)) { problems.push({ uuid, problem: 'two files for the same UUID' }); continue; }
    found.add(uuid);
    if (excluded.has(uuid)) continue;
    const path = join(dir, file);
    stamps.push([path, stamp(path)]);
    const user = parseUser(readFileSync(path, 'utf8'), { parse, uuidVersion: match[2].toLowerCase(), now });
    if (user.problem) problems.push({ uuid, problem: user.problem });
    else users.push({ uuid, ...user });
  }

  const changed = stamps.some(([path, before]) => { try { return stamp(path) !== before; } catch { return true; } });
  if (changed || list().join('/') !== files.join('/')) {
    throw new Error('The userdata folder changed while it was being read, so a server is still using it. Stop the server and work from a copy.');
  }
  const unmatched = [...excluded].filter((uuid) => !found.has(uuid));
  if (unmatched.length) throw new Error(`--exclude names a player with no file in this folder: ${unmatched.join(', ')}`);
  return { users, problems, ignored };
}

/** The name as Treasury can store it, or null. */
export const usableName = (name) => (name !== null && NAME.test(name) ? name : null);
