import { readdirSync, readFileSync, statSync } from 'node:fs';
import { join, relative } from 'node:path';
import { expect, it } from 'vitest';
import { unfurlTarget } from '@/lib/unfurl';

const ROOT = process.cwd();
function files(dir: string): string[] {
  return readdirSync(join(ROOT, dir)).flatMap((entry) => {
    const path = join(dir, entry);
    return statSync(join(ROOT, path)).isDirectory() ? files(path) : /\.tsx?$/.test(entry) ? [path] : [];
  });
}

// The unguarded* market loaders skip the linked-viewer check. Only unfurl
// cards may call them: the proxy budgets anonymous card renders, but nothing
// else stands between those loaders and an anonymous request.
it('only unfurl cards import the unguarded market loaders', () => {
  const importers = [...files('app'), ...files('components'), ...files('lib')]
    .filter((f) => f !== join('lib', 'services', 'market.ts'))
    .filter((f) => /\bunguarded[A-Z]\w*/.test(readFileSync(join(ROOT, f), 'utf8')));
  expect(importers.length).toBeGreaterThan(0);
  for (const file of importers) expect(relative(ROOT, join(ROOT, file))).toMatch(/^app\/.*\/opengraph-image\.tsx$/);
});

// Every card the proxy serves anonymously must exist, or crawlers get a 404 image.
it.each(['/players/Alice', '/firms/Acme', '/accounts/1', '/chestshop/items/DIAMOND', '/market', '/market/activity', '/chestshop', '/chestshop/shops', '/economy/wealth', '/economy/taxation', '/money-flow'])('%s has a card file', (path) => {
  expect(unfurlTarget(path)).not.toBeNull();
  const route = path.replace(/^\/players\/[^/]+/, '/players/[name]').replace(/^\/firms\/[^/]+/, '/firms/[firmName]')
    .replace(/^\/accounts\/[^/]+/, '/accounts/[accountId]').replace(/^\/chestshop\/items\/[^/]+/, '/chestshop/items/[itemKey]');
  expect(statSync(join(ROOT, 'app', route, 'opengraph-image.tsx')).isFile()).toBe(true);
});
