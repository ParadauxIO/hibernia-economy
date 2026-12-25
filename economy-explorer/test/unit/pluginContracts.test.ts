import { describe, expect, it } from 'vitest';
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { DELIBERATELY_OTHER, PLUGIN_CATEGORIES, categorize } from '@/lib/categories';

// The plugins write the ledger's plugin_system; the Explorer maps it to a
// category at read time. A writer name the map does not know falls into Other
// silently, so every writer constant in the Java sources must be a key of
// PLUGIN_CATEGORIES or be listed in DELIBERATELY_OTHER.

const ROOT = resolve(__dirname, '../../..');
const MODULES = ['treasury', 'business', 'chestshop', 'realty', 'treasury-api-plugin', 'treasury-rest-api'];
const WRITER = /\b\w*(?:PLUGIN_SYSTEM|PLUGIN_NAME)\s*=\s*"([^"]+)"/g;

function javaFiles(dir: string): string[] {
  if (!existsSync(dir)) return [];
  return readdirSync(dir).flatMap((name) => {
    const path = join(dir, name);
    return statSync(path).isDirectory() ? javaFiles(path) : path.endsWith('.java') ? [path] : [];
  });
}

// Writers that pass the name as a literal: `.pluginSystem("x")`, or the string
// just before the dedup key of a TransferRequest, TaxCollection or collectRateTax
// call. Only files that make such a call are scanned, so UI strings do not match.
const WRITER_CALL = /new TransferRequest\(|TaxCollection\.\w+\(|collectRateTax\(|\.pluginSystem\(/;
const LITERAL_WRITERS = [/\.pluginSystem\("([^"]+)"\)/g, /"([A-Za-z][\w-]*)",\s*(?:dedupKey|null)\)/g];

const found = new Map<string, string>();
for (const moduleName of MODULES) {
  for (const file of javaFiles(join(ROOT, moduleName, 'src/main/java'))) {
    const source = readFileSync(file, 'utf8');
    for (const match of source.matchAll(WRITER)) found.set(match[1]!.toLowerCase(), file.slice(ROOT.length + 1));
    if (!WRITER_CALL.test(source)) continue;
    for (const pattern of LITERAL_WRITERS) {
      for (const match of source.matchAll(pattern)) found.set(match[1]!.toLowerCase(), file.slice(ROOT.length + 1));
    }
  }
}

describe.skipIf(found.size === 0)('plugin_system writers and the category map', () => {
  it('finds the known writer constants', () => {
    expect([...found.keys()]).toEqual(expect.arrayContaining(['treasury-pay', 'business-direct-debit', 'treasuryvaultbridge', 'eco', 'chestshop', 'treasury', 'business', 'rest-api', 'businessplugin']));
  });

  it.each([...found.entries()])('categorises writer %s (%s) or lists it as deliberately Other', (name) => {
    expect(name in PLUGIN_CATEGORIES || DELIBERATELY_OTHER.includes(name)).toBe(true);
  });

  it('keeps the deliberately-Other list free of names that are mapped', () => {
    for (const name of DELIBERATELY_OTHER) expect(PLUGIN_CATEGORIES).not.toHaveProperty(name);
  });
});

describe('/pay and direct-debit categories', () => {
  const flow = (pluginKey: string, counterpartyType: 'PERSONAL' | 'GOVERNMENT') =>
    categorize({ pluginKey, taxKind: null, counterpartyType, direction: 'out', internal: false });

  it('files Treasury-Pay between players and firms as Transfers', () => {
    expect(flow('Treasury-Pay', 'PERSONAL')).toBe('transfers');
  });
  it('files Treasury-Pay with a government account as Other, like Treasury transfers', () => {
    expect(flow('Treasury-Pay', 'GOVERNMENT')).toBe('other');
  });
  it('files direct-debit collections under Business', () => {
    expect(flow('business-direct-debit', 'PERSONAL')).toBe('business');
  });
});
