import { describe, expect, it } from 'vitest';
import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { join, resolve } from 'node:path';

// ledger_txns.tax_kind is a generated column that classifies a row by its
// plugin_system and message text (V51). The writers are Java; the classifier
// is SQL, so a reworded message silently drops out of the tax pages. This test
// reads each writer's message and plugin_system out of its Java source and
// checks that the SQL patterns still match (ADT-299).

const ROOT = resolve(__dirname, '../../..');
const MIGRATIONS = join(ROOT, 'economy-flyway/src/main/resources/db/migration');

type Branch = { pluginSystem: string; kind: string; equals: string[]; likes: string[] };

/** The WHEN branches of the newest migration that defines the tax_kind column. */
function taxKindBranches(): Branch[] {
  const files = readdirSync(MIGRATIONS)
    .map((name) => ({ name, version: Number(/^V(\d+)__/.exec(name)?.[1] ?? NaN) }))
    .filter((f) => Number.isFinite(f.version))
    .sort((a, b) => b.version - a.version);
  for (const { name } of files) {
    const sql = readFileSync(join(MIGRATIONS, name), 'utf8');
    if (!/MODIFY COLUMN tax_kind[\s\S]*?GENERATED ALWAYS AS/.test(sql)) continue;
    const branches: Branch[] = [];
    for (const m of sql.matchAll(/WHEN plugin_system = '([^']+)' AND ([\s\S]+?) THEN '(\w+)'/g)) {
      const cond = m[2]!;
      branches.push({
        pluginSystem: m[1]!.toLowerCase(),
        kind: m[3]!,
        equals: [...cond.matchAll(/message = '([^']*)'/g)].map((x) => x[1]!),
        likes: [...cond.matchAll(/message LIKE '([^']*)'/g)].map((x) => x[1]!),
      });
    }
    return branches;
  }
  return [];
}

/** SQL LIKE with `%` and `_`, case-insensitive like the ledger's collation. */
function like(value: string, pattern: string): boolean {
  const source = pattern.replace(/[.*+?^${}()|[\]\\]/g, '\\$&').replace(/%/g, '[\\s\\S]*').replace(/_/g, '[\\s\\S]');
  return new RegExp(`^${source}$`, 'i').test(value);
}

function classify(branches: Branch[], pluginSystem: string, message: string): string | null {
  for (const b of branches) {
    if (b.pluginSystem !== pluginSystem.toLowerCase()) continue;
    if (b.equals.some((e) => e.toLowerCase() === message.toLowerCase()) || b.likes.some((p) => like(message, p))) return b.kind;
  }
  return null;
}

function read(path: string): string {
  return readFileSync(join(ROOT, path), 'utf8');
}

function first(source: string, pattern: RegExp, what: string): string {
  const match = pattern.exec(source);
  if (!match) throw new Error(`${what} not found in the Java source`);
  return match[1]!;
}

const ladder = ' [bracket:0:1000:0.05]'; // BalanceTaxBrackets.Bracket#ledgerTag

/** Each tax writer: the Java file, its plugin_system, and a rendered message. */
const WRITERS = [
  {
    kind: 'personal',
    file: 'treasury/src/main/java/io/paradaux/treasury/services/impl/BalanceTaxServiceImpl.java',
    pluginSystem: (s: string) => first(s, /VIRTUAL_TREASURY_INITIATOR,\s*"([^"]+)",\s*dedupKey\b/, 'plugin_system'),
    messages: (s: string) => {
      const head = first(s, /"(Personal balance tax \()"/, 'message');
      return [`${head}1d 2h @ 5%/wk)`, `${head}1d 2h @ 5%/wk)${ladder}`];
    },
  },
  {
    kind: 'corporate',
    file: 'business/src/main/java/io/paradaux/business/services/impl/FirmBalanceTaxServiceImpl.java',
    pluginSystem: (s: string) => first(s, /String\s+PLUGIN_SYSTEM\s*=\s*"([^"]+)"/, 'plugin_system'),
    messages: (s: string) => {
      const head = first(s, /"(Weekly Corporate Balance Tax)"\s*\+\s*bracket\s*\.\s*ledgerTag\s*\(\s*\)/, 'message');
      return [head, `${head}${ladder}`];
    },
  },
  {
    kind: 'income',
    file: 'treasury/src/main/java/io/paradaux/treasury/internal/api/TaxApiImpl.java',
    pluginSystem: (s: string) => first(s, /VIRTUAL_TREASURY_INITIATOR,\s*"([^"]+)",\s*null/, 'plugin_system'),
    messages: (s: string) => [`${first(s, /"(Income tax on deposit from )"\s*\+\s*pluginName/, 'message')}Eco ($10.00)`],
  },
  {
    kind: 'sales',
    file: 'chestshop/src/main/java/io/paradaux/chestshop/services/impl/EconomyServiceImpl.java',
    pluginSystem: (s: string) => first(s, /initiatorUuid,\s*"([^"]+)",\s*dedupKey\s*\)/, 'plugin_system'),
    messages: (s: string) => [`${first(s, /"(ChestShop sales tax \()"/, 'message')}5% of 10.00) — Sold 1 DIAMOND`],
  },
] as const;

const branches = taxKindBranches();

describe.skipIf(!existsSync(MIGRATIONS))('tax_kind generated column and the writers\' messages', () => {
  it('finds the four classifier branches', () => {
    expect(branches.map((b) => b.kind).sort()).toEqual(['corporate', 'income', 'personal', 'sales']);
  });

  for (const writer of WRITERS) {
    it(`classifies the ${writer.kind} tax message as ${writer.kind}`, () => {
      const source = read(writer.file);
      const pluginSystem = writer.pluginSystem(source);
      for (const message of writer.messages(source)) {
        expect(classify(branches, pluginSystem, message), `${pluginSystem}: ${message}`).toBe(writer.kind);
      }
    });
  }

  it('does not classify an unrelated message from a tax writer', () => {
    expect(classify(branches, 'treasury', 'Payment for services')).toBeNull();
    expect(classify(branches, 'business', 'Personal balance tax (1d @ 5%/wk)')).toBeNull();
  });
});
