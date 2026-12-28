import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Viewer } from '@/lib/auth/viewer';
import type * as FeatureFlags from '@/lib/featureFlags';
import { permissionsFor } from '../role-fixtures';

const flag = vi.hoisted(() => vi.fn<(key: string) => Promise<boolean>>());
vi.mock('@/lib/featureFlags', async (original) => ({
  ...(await original<typeof FeatureFlags>()),
  isFeatureEnabled: flag,
}));
import { developerAppsAvailable, requireDeveloperApps } from '@/lib/developerApps/gate';
import { FeatureDisabledError } from '@/lib/featureFlags';

const player: Viewer = {
  anon: false, keycloakSub: 'k', minecraftUuid: '00000000-0000-0000-0000-00000000a1ce', minecraftName: 'Alice',
  linked: true, role: 'player', capabilities: ['player'], permissions: permissionsFor('player'),
};
const admin: Viewer = { ...player, permissions: permissionsFor('admin') };

beforeEach(() => flag.mockReset().mockResolvedValue(false));

describe('developer apps gate', () => {
  it('is shut to players while the flag is off, with the 404 feature error', async () => {
    await expect(developerAppsAvailable(player)).resolves.toBe(false);
    await expect(requireDeveloperApps(player)).rejects.toThrow(FeatureDisabledError);
    expect(flag).toHaveBeenCalledWith('treasury.developer_apps');
  });
  it('opens for apps.preview with the flag off, and for everyone linked with it on', async () => {
    await expect(developerAppsAvailable(admin)).resolves.toBe(true);
    flag.mockResolvedValue(true);
    await expect(developerAppsAvailable(player)).resolves.toBe(true);
  });
  it('is never open to signed-out or unlinked visitors', async () => {
    flag.mockResolvedValue(true);
    for (const viewer of [
      { ...admin, linked: false, minecraftUuid: null },
      { anon: true, role: null, capabilities: [], permissions: [], keycloakSub: null, minecraftUuid: null, minecraftName: null, linked: false } as Viewer,
    ]) await expect(developerAppsAvailable(viewer)).resolves.toBe(false);
  });
});
