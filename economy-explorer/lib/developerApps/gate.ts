import 'server-only';
import { hasPermission } from '@/lib/auth/policy';
import type { Viewer } from '@/lib/auth/viewer';
import { FeatureDisabledError, isFeatureEnabled } from '@/lib/featureFlags';

export const DEVELOPER_APPS_FLAG = 'treasury.developer_apps';

/**
 * Who may use developer apps and manage API keys on the web (see
 * wiki/developer-apps.md): a signed-in, linked player, while the flag is on or
 * when they hold `apps.preview`.
 *
 * Evaluate this before any query on a V79 table or on `api_keys.label`: with the
 * flag off the schema may not be there yet. `apps.preview` is seeded by V79, so
 * holding it proves the tables exist.
 */
export async function developerAppsAvailable(viewer: Viewer): Promise<boolean> {
  if (viewer.anon || !viewer.linked || !viewer.minecraftUuid) return false;
  return hasPermission(viewer, 'apps.preview') || isFeatureEnabled(DEVELOPER_APPS_FLAG);
}

/** The service and action boundary: throws the 404 feature error unless the gate passes. */
export async function requireDeveloperApps(viewer: Viewer): Promise<void> {
  if (!await developerAppsAvailable(viewer)) throw new FeatureDisabledError();
}
