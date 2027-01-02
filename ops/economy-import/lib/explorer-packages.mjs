import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';

/** ops/ has no dependencies of its own: the MySQL driver and the YAML parser are the Explorer's. */
export function fromExplorer(name) {
  const explorer = fileURLToPath(new URL('../../../economy-explorer/package.json', import.meta.url));
  try {
    return createRequire(explorer)(name);
  } catch {
    throw new Error(`The ${name} package is missing. Run \`npm ci\` in economy-explorer first.`);
  }
}
