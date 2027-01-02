package io.paradaux.chestshop.services;

import org.bukkit.inventory.ItemStack;

/**
 * Owns the item-code <em>logic</em>: serialising an {@link ItemStack} to/from the
 * short Base62 code shops put on signs, the find-or-create that keeps the store
 * deduplicated, and the one-time re-serialisation when the server's item data
 * version changes. All persistence is delegated to the {@code ItemCodeMapper}.
 *
 * <p>This is the service half of the {@code ItemDatabase} split: the old class
 * mixed YAML/Base64 encoding, find-or-create business rules, and raw SQLite access in
 * one place; that DB access now lives in the MyBatis mapper, leaving this a pure,
 * testable service.
 */
public interface ItemCodeService {

    /**
     * Rewrites the stored items if the server's data version advanced, or if they were stored before
     * their text had a fixed order. {@code items.db} is copied first; without a copy nothing is rewritten.
     *
     * @return whether a rewrite was due, so signs may now resolve to different items or codes
     */
    boolean migrateIfNeeded();

    /**
     * The short Base62 code of an item that already has a store row, or {@code null} if it has none.
     * Read-only: never writes to the store. Returns the same code {@link #getOrCreateItemCode} would
     * for every item that has a row.
     */
    String findItemCode(ItemStack item);

    /**
     * The short Base62 code for an item, creating a store row for it if new. Only shop creation and
     * item registration should call this; everything that merely names or matches an item uses
     * {@link #findItemCode}.
     */
    String getOrCreateItemCode(ItemStack item);

    /** Whether an item has a store row, would be a new row, or is over the configured size cap. */
    enum Storage {
        STORED,
        NEW,
        TOO_LARGE
    }

    /**
     * Whether {@code item} already has a store row, could be given one, or is above
     * {@code ITEM_REGISTRATION_MAX_CODE_LENGTH}. Read-only. An item that has a row is {@code STORED}
     * whatever its size.
     */
    Storage storageOf(ItemStack item);

    /** The {@link ItemStack} a code refers to, or {@code null} if unknown/corrupt. */
    ItemStack getFromCode(String code);

    /**
     * The canonical sign string for {@code item} (material + durability + #code), within {@code maxWidth}
     * (0 = unlimited). Read-only: an item with custom data but no stored code gets no {@code #code} part.
     */
    String encode(ItemStack item, int maxWidth);

    /** As {@link #encode}, but stores the item first if it has custom data and no code yet. */
    String encodeAndRegister(ItemStack item, int maxWidth);

    /** The {@link ItemStack} for a canonical sign string (material + durability + #code),
     * or an exact stored-item reference (#code), or {@code null}. */
    ItemStack decode(String itemName);
}
