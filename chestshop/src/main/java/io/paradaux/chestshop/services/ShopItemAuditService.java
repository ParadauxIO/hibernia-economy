package io.paradaux.chestshop.services;

/**
 * After the stored items are updated (see {@link ItemCodeService#migrateIfNeeded}), re-reads the item
 * of each active shop sign and reports the shops whose sign now resolves to a different item than the
 * one registered (ADT-265). Another code for the same item is not a difference. Shops are only
 * reported, never deactivated or changed.
 *
 * <p>The registry is read once on a worker thread, before shop discovery rewrites any row. Sign
 * lines are then read on the main thread in small per-tick batches, only in loaded chunks (a chunk
 * is checked when it loads); parsing the item and building its key read the item store, so they run
 * off the main thread. The pass ends after 30 minutes.
 * Each difference is logged and online staff with {@code ChestShop.admin} are told.
 */
public interface ShopItemAuditService {

    /**
     * Start a pass. {@code afterSnapshot} runs on the main thread once the registry rows are in
     * memory, or at once if no pass starts (registry off, or one is already running). Shop
     * discovery must not start before it, because discovery overwrites the stored item keys.
     */
    void queue(Runnable afterSnapshot);

    /** Shops found so far whose sign resolves to a different item than the registry holds. */
    int mismatchCount();
}
