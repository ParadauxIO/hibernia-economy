/**
 * Reads the "after" state for an audit row once the change is already committed.
 * A failed read must not make the action report failure, so it is logged at error
 * level and the row records no after-state (null).
 */
export async function readAfter<T>(read: () => Promise<T>): Promise<T | null> {
  try {
    return await read();
  } catch (error) {
    console.error('[audit] could not read the state after a committed change:', error);
    return null;
  }
}
