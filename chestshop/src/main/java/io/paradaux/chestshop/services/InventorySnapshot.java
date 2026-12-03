package io.paradaux.chestshop.services;

import io.paradaux.chestshop.utils.InventoryUtil;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

/**
 * A container's storage slots copied on the main thread, so stock and capacity can be counted
 * on a worker (PAR-586). Bukkit hands out mirrors of the live stacks, so each slot is cloned.
 */
public record InventorySnapshot(ItemStack[] contents, int maxStackSize) {

    /** Must be called on the main thread; {@code null} for a missing inventory. */
    public static InventorySnapshot of(Inventory inventory) {
        if (inventory == null) return null;
        ItemStack[] live = InventoryUtil.getStorageContents(inventory);
        if (live == null) live = new ItemStack[0];
        ItemStack[] copy = new ItemStack[live.length];
        for (int i = 0; i < live.length; i++) {
            copy[i] = live[i] == null ? null : live[i].clone();
        }
        return new InventorySnapshot(copy, inventory.getMaxStackSize());
    }
}
