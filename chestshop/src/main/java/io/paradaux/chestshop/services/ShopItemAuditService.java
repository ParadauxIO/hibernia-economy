package io.paradaux.chestshop.services;

/**
 * After a server data-version change, re-reads the item of each active shop sign and reports the
 * shops whose sign now resolves to a different item than the one registered (ADT-265). Shops are
 * only reported, never deactivated or changed.
 *
 * <p>The registry is read off the main thread in one pass; signs are then checked on the main
 * thread in small per-tick batches, only in chunks that are loaded (a chunk is checked when it
 * loads). Each difference is logged and online staff with {@code ChestShop.admin} are told.
 */
public interface ShopItemAuditService {

    /** Start a pass. One pass at a time; a call while one is running is ignored. */
    void queue();

    /** Shops found so far whose sign resolves to a different item than the registry holds. */
    int mismatchCount();
}
