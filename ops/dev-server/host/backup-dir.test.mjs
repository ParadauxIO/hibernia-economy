import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { adoptLegacyBackups, backupDir } from './backup-dir.mjs';

test('backups live beside the server directory, never inside it', () => {
  assert.equal(backupDir('/srv/clone', {}), '/srv/.sandbox-prod-config/clone');
  assert.equal(backupDir('/srv/clone', { SANDBOX_BACKUP_DIR: '/var/lib/sandbox' }), '/var/lib/sandbox');
  assert.throws(() => backupDir('/srv/clone', { SANDBOX_BACKUP_DIR: '/srv/clone/.sandbox/prod-config' }), /outside/);
  assert.throws(() => backupDir('/srv/clone', { SANDBOX_BACKUP_DIR: '/srv/clone' }), /outside/);
});

test('legacy backups are moved out of the server directory', () => {
  const base = fs.mkdtempSync(path.join(os.tmpdir(), 'backup-dir-'));
  try {
    const root = path.join(base, 'clone');
    const legacy = path.join(root, '.sandbox', 'prod-config', 'plugins', 'X');
    fs.mkdirSync(legacy, { recursive: true });
    fs.writeFileSync(path.join(legacy, 'config.yml'), 'production');
    const dir = backupDir(root, {});
    assert.equal(adoptLegacyBackups(root, dir), true);
    assert.equal(fs.readFileSync(path.join(dir, 'plugins/X/config.yml'), 'utf8'), 'production');
    assert.equal(fs.existsSync(path.join(root, '.sandbox', 'prod-config')), false);
    assert.equal(adoptLegacyBackups(root, dir), false);
  } finally { fs.rmSync(base, { recursive: true, force: true }); }
});
