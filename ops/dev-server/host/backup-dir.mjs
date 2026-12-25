import fs from 'node:fs';
import path from 'node:path';

// Where the production copy of a scrubbed config is kept. It must be outside `root`:
// the server's sandbox mounts `root` read-write, and these files hold the values the
// scrub removed.
export function backupDir(root, env = process.env) {
  const dir = env.SANDBOX_BACKUP_DIR ?? path.join(path.dirname(root), '.sandbox-prod-config', path.basename(root));
  const relative = path.relative(root, dir);
  if (!relative.startsWith('..') && !path.isAbsolute(relative)) {
    throw new Error(`The production config backups must be outside ${root}, not in ${dir}`);
  }
  return dir;
}

// Earlier versions kept the backups in <root>/.sandbox/prod-config. Move them out
// (once) so the sandbox no longer sees them.
export function adoptLegacyBackups(root, dir) {
  const legacy = path.join(root, '.sandbox', 'prod-config');
  if (!fs.existsSync(legacy)) return false;
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  fs.cpSync(legacy, dir, { recursive: true, force: false, errorOnExist: false });
  fs.rmSync(legacy, { recursive: true, force: true });
  return true;
}
