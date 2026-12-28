import 'server-only';
import { notFound } from 'next/navigation';
import { developerAppsAvailable } from '@/lib/developerApps/gate';
import { getViewer } from '@/lib/auth/viewer';
import { NotFoundError } from '@/lib/errors';
import { meGate } from '@/lib/services/me';

/**
 * The /me gates, then the developer apps gate. Returns the viewer, or the /me
 * gate to show; a linked player the feature is shut to gets the 404 page.
 */
export async function developerPageViewer() {
  const viewer = await getViewer();
  const gate = meGate(viewer);
  if (gate.ok && !await developerAppsAvailable(viewer)) notFound();
  return { viewer, gate };
}

/** Turns "that is not yours" into the 404 page. */
export async function orNotFound<T>(work: Promise<T>): Promise<T> {
  try {
    return await work;
  } catch (e) {
    if (e instanceof NotFoundError) notFound();
    throw e;
  }
}
