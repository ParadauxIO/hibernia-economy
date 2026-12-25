import { describe, expect, it } from 'vitest';
import { readFileSync, readdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { grantSources } from '@/lib/firmPermissions';

// grantSources() mirrors the inclusive tiers of the firm_treasury_access view:
// a node is also granted by every node of a higher tier. The view is SQL, so
// this test reads its tier table from the migration that defines it (ADT-299).

const MIGRATIONS = resolve(__dirname, '../../../economy-flyway/src/main/resources/db/migration');

function viewDefinition(): string {
  const files = readdirSync(MIGRATIONS)
    .map((name) => ({ name, version: Number(/^V(\d+)__/.exec(name)?.[1] ?? NaN) }))
    .filter((f) => Number.isFinite(f.version))
    .sort((a, b) => b.version - a.version);
  for (const { name } of files) {
    const sql = readFileSync(join(MIGRATIONS, name), 'utf8');
    const match = /CREATE OR REPLACE VIEW firm_treasury_access AS([\s\S]*?);/.exec(sql);
    if (match) return match[1]!;
  }
  throw new Error('firm_treasury_access is not defined by any migration');
}

/** node -> tier (3 authorize, 2 spend, 1 read) as the view's CASE assigns them. */
function tiers(): Map<string, number> {
  const sql = viewDefinition();
  const caseBody = /CASE permission([\s\S]*?)END/.exec(sql)![1]!;
  const result = new Map<string, number>();
  for (const m of caseBody.matchAll(/WHEN '([^']+)' THEN (\d)/g)) result.set(m[1]!, Number(m[2]));
  const list = /permission IN \(([^)]*)\)/.exec(sql)![1]!;
  const lowest = Math.min(...result.values()) - 1; // the ELSE branch
  for (const m of list.matchAll(/'([^']+)'/g)) if (!result.has(m[1]!)) result.set(m[1]!, lowest);
  return result;
}

describe('grantSources and the firm_treasury_access tiers', () => {
  const view = tiers();

  it('reads the three tiers from the view', () => {
    expect(Object.fromEntries(view)).toEqual({ 'money.authorize': 3, 'money.spend': 2, 'finance.read': 1 });
  });

  it.each([...view.entries()])('lists as sources of %s exactly the nodes at its tier or above', (node, tier) => {
    const expected = [...view.entries()].filter(([, t]) => t >= tier).map(([n]) => n);
    expect(grantSources(node).sort()).toEqual(expected.sort());
  });

  it.each(['finance.balance', 'finance.history'])('treats %s as granted by the finance.read tier', (node) => {
    expect(grantSources(node).sort()).toEqual([node, ...grantSources('finance.read')].sort());
  });

  it('lists only the node itself for a permission outside the tiers', () => {
    expect(grantSources('sales.read')).toEqual(['sales.read']);
  });
});
