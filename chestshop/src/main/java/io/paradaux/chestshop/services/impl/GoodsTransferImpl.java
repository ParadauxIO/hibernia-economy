package io.paradaux.chestshop.services.impl;

import static io.paradaux.chestshop.model.Transaction.TransactionType.BUY;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.EconomyService.SettleResult;
import io.paradaux.chestshop.services.GoodsTransfer;
import io.paradaux.chestshop.services.InventoryService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.impl.TradeRecoveryService.Owed;
import io.paradaux.chestshop.utils.InventoryUtil;
import io.paradaux.chestshop.utils.MaterialUtil;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

/**
 * The goods leg of a trade (PAR-317, ADT-232). The goods leave their source in {@link #take}, all or
 * nothing, and the trade keeps them while the money settles; {@link #deliver} or {@link #giveBack}
 * then places them according to the ledger's answer, returning what it can and never destroying
 * what it cannot: goods owed to an online client are dropped at the client, anything else is written
 * to the recovery log. The client's side is always the inventory the player holds now, which after a
 * respawn or a rejoin is not the one the trade was prepared with. A client who is dead holds nothing
 * that outlasts the respawn, so they are treated like one who is offline.
 */
@Singleton
@Slf4j
public class GoodsTransferImpl implements GoodsTransfer {

    /** Where held goods are going. */
    private enum Destination {
        CLIENT,
        SHOP
    }

    private final InventoryService inventoryService;
    private final ChestShopConfiguration config;
    private final TradeRecoveryService recovery;
    private final ShopBlockService shopBlocks;

    @Inject
    GoodsTransferImpl(
            InventoryService inventoryService,
            ChestShopConfiguration config,
            TradeRecoveryService recovery,
            ShopBlockService shopBlocks) {
        this.inventoryService = inventoryService;
        this.config = config;
        this.recovery = recovery;
        this.shopBlocks = shopBlocks;
    }

    @Override
    public ItemStack[] take(Transaction event) {
        boolean buy = event.getTransactionType() == BUY;
        if (event.isUnlimitedOwner() && buy) {
            // An unlimited admin shop has no container to take from: the stock is made for the client.
            return cloneAll(event.getStock());
        }
        // A buy takes from the shop's container; a sell (also at an unlimited admin shop) from the client.
        Inventory source = buy ? event.getOwnerInventory() : clientInventory(event, holder(event.getClient()));
        if (source == null) {
            return null; // the client has left or died: there is nothing to take the goods from
        }
        ItemStack[] before = cloneContents(source);
        try {
            int leftOver = 0;
            for (ItemStack item : event.getStock()) {
                leftOver += inventoryService.remove(item, source);
            }
            if (leftOver > 0) {
                source.setContents(before);
                return null;
            }
            ItemStack[] held = removedFrom(before, source.getContents());
            refresh(source.getHolder());
            return held;
        } catch (Throwable failure) {
            // Whatever stopped the removal, an Error included, the source gets back what it held.
            source.setContents(before);
            throw failure;
        }
    }

    @Override
    public Placement deliver(Transaction event, ItemStack[] held) {
        boolean buy = event.getTransactionType() == BUY;
        if (!buy && event.isUnlimitedOwner()) {
            return Placement.COMPLETE; // an unlimited admin shop takes the goods and keeps nothing
        }
        return place(
                event,
                held,
                buy ? Destination.CLIENT : Destination.SHOP,
                TradeRecoveryService.REASON_NOT_DELIVERED,
                SettleResult.SETTLED);
    }

    @Override
    public Placement giveBack(Transaction event, ItemStack[] held) {
        boolean buy = event.getTransactionType() == BUY;
        if (buy && event.isUnlimitedOwner()) {
            return Placement.COMPLETE; // the goods were only made for the client; there is nothing to return
        }
        return place(
                event,
                held,
                buy ? Destination.SHOP : Destination.CLIENT,
                TradeRecoveryService.REASON_NOT_RETURNED,
                SettleResult.REFUSED);
    }

    @Override
    public void retainForReview(Transaction event, ItemStack[] held) {
        recovery.recordOutstanding(
                event,
                TradeRecoveryService.REASON_SETTLEMENT_UNKNOWN,
                SettleResult.UNKNOWN,
                Owed.UNDECIDED,
                held,
                null);
    }

    /**
     * Put {@code held} into {@code destination}, as much as fits. The rest is dropped at the client if
     * the destination is the client and they are online, else recorded for staff. Every item ends up
     * in exactly one of the three: what is dropped or recorded is what did not go in.
     */
    private Placement place(
            Transaction event, ItemStack[] held, Destination destination, String reason, SettleResult settlement) {
        List<ItemStack> remainder = new ArrayList<>();
        Throwable failure = null;
        // The client as they are now, or null if the goods are not theirs to get or they cannot hold
        // them (offline or dead).
        Player client = destination == Destination.CLIENT ? holder(event.getClient()) : null;
        Inventory target =
                destination == Destination.CLIENT ? clientInventory(event, client) : liveShopInventory(event);
        for (ItemStack item : held) {
            if (target == null) {
                remainder.add(item.clone());
                continue;
            }
            int wanted = item.getAmount();
            int before = amountOrUnknown(item, target);
            try {
                int leftOver = config.isStackTo64()
                        ? inventoryService.add(item, target, 64)
                        : inventoryService.add(item, target);
                addRest(remainder, item, leftOver);
            } catch (RuntimeException itemFailure) {
                failure = itemFailure;
                addRest(remainder, item, notPlaced(item, wanted, target, before));
            }
        }
        if (target != null) {
            refresh(target.getHolder());
        }
        if (remainder.isEmpty()) {
            return Placement.COMPLETE;
        }

        int dropped = 0;
        if (client != null) {
            int outstanding = countItems(remainder);
            Undropped undropped = drop(client, remainder);
            remainder = undropped.items();
            dropped = outstanding - countItems(remainder);
            if (undropped.failure() != null) {
                failure = undropped.failure();
            }
            if (remainder.isEmpty()) {
                return new Placement(dropped, 0);
            }
        }
        recovery.recordOutstanding(
                event,
                reason,
                settlement,
                destination == Destination.CLIENT ? Owed.CLIENT : Owed.SHOP_OWNER,
                remainder.toArray(new ItemStack[0]),
                failure);
        return new Placement(dropped, countItems(remainder));
    }

    /**
     * The player as they are now if they can hold goods, or {@code null} if they are offline or dead.
     * What is put into a dead player's inventory is not there after the respawn unless the world
     * keeps inventories, so goods owed to them go to the recovery log like an offline player's.
     */
    private static Player holder(Player clicked) {
        Player now = LiveSession.of(clicked);
        return now == null || now.isDead() ? null : now;
    }

    /**
     * The inventory {@code client} holds now, or {@code null} if they cannot hold goods ({@code
     * client} is null). A trade prepared with the player's own inventory uses the one they hold now;
     * one prepared with another inventory keeps it.
     */
    private static Inventory clientInventory(Transaction event, Player client) {
        if (client == null) {
            return null;
        }
        Inventory prepared = event.getClientInventory();
        return prepared instanceof PlayerInventory ? client.getInventory() : prepared;
    }

    private static void addRest(List<ItemStack> remainder, ItemStack item, int amount) {
        if (amount > 0) {
            ItemStack rest = item.clone();
            rest.setAmount(amount);
            remainder.add(rest);
        }
    }

    /** How much of {@code item} the inventory holds, or {@code -1} if it cannot be counted. */
    private int amountOrUnknown(ItemStack item, Inventory inventory) {
        try {
            return inventoryService.getAmount(item, inventory);
        } catch (RuntimeException uncountable) {
            return -1;
        }
    }

    /**
     * How much of a stack of {@code wanted} is not in {@code target} after an add that threw: the
     * amount less what the inventory gained, since a failed add may have placed part of it. All of it
     * if the inventory cannot be counted.
     */
    private int notPlaced(ItemStack item, int wanted, Inventory target, int before) {
        int after = before < 0 ? -1 : amountOrUnknown(item, target);
        if (after < 0) {
            return wanted;
        }
        return Math.max(0, wanted - Math.max(0, after - before));
    }

    /**
     * The shop's container as it is now, or {@code null} if it is no longer the container the trade
     * started with: items put into an inventory that no longer belongs to a block would be lost.
     */
    private Inventory liveShopInventory(Transaction event) {
        Inventory expected = event.getOwnerInventory();
        if (expected == null) {
            return null;
        }
        if (event.getSign() == null) {
            return expected;
        }
        try {
            Container container = shopBlocks.liveContainer(event.getSign());
            if (container == null) {
                return null;
            }
            Inventory now = container.getInventory();
            return TradeValidatorImpl.isSameInventory(now, expected) ? now : null;
        } catch (RuntimeException unreadable) {
            log.warn("ChestShop could not read the shop's container to place a trade's goods", unreadable);
            return null;
        }
    }

    /** What a drop left undropped, and the failure that stopped it, if one did. */
    private record Undropped(List<ItemStack> items, RuntimeException failure) {}

    /**
     * Drop {@code items} at the client, a stack at a time. A stack counts as dropped once the world has
     * taken it; after the first failure nothing more is tried, and the rest comes back undropped.
     */
    private static Undropped drop(Player client, List<ItemStack> items) {
        List<ItemStack> undropped = new ArrayList<>();
        RuntimeException failure = null;
        for (ItemStack item : items) {
            int left = item.getAmount();
            if (failure == null) {
                try {
                    int perStack = Math.max(1, item.getMaxStackSize());
                    while (left > 0) {
                        ItemStack part = item.clone();
                        part.setAmount(Math.min(left, perStack));
                        client.getWorld().dropItemNaturally(client.getLocation(), part);
                        left -= part.getAmount();
                    }
                } catch (RuntimeException dropFailure) {
                    failure = dropFailure;
                }
            }
            addRest(undropped, item, left);
        }
        return new Undropped(undropped, failure);
    }

    private static int countItems(List<ItemStack> items) {
        int total = 0;
        for (ItemStack item : items) {
            total += item.getAmount();
        }
        return total;
    }

    /** The stacks that left {@code before} to make {@code after}: what a removal actually took. */
    private static ItemStack[] removedFrom(ItemStack[] before, ItemStack[] after) {
        List<ItemStack> removed = new ArrayList<>();
        for (int slot = 0; slot < before.length; slot++) {
            ItemStack was = before[slot];
            if (MaterialUtil.isEmpty(was)) {
                continue;
            }
            // A removal only lowers the amount in a slot (or empties it), so the slot still holds the same item.
            int remaining = MaterialUtil.isEmpty(after[slot]) ? 0 : after[slot].getAmount();
            if (remaining < was.getAmount()) {
                ItemStack taken = was.clone();
                taken.setAmount(was.getAmount() - remaining);
                removed.add(taken);
            }
        }
        return removed.toArray(new ItemStack[0]);
    }

    private static ItemStack[] cloneAll(ItemStack[] items) {
        ItemStack[] copy = new ItemStack[items.length];
        for (int i = 0; i < items.length; i++) {
            copy[i] = items[i].clone();
        }
        return copy;
    }

    private static ItemStack[] cloneContents(Inventory inventory) {
        ItemStack[] contents = inventory.getContents();
        ItemStack[] copy = new ItemStack[contents.length];
        for (int i = 0; i < contents.length; i++) {
            copy[i] = contents[i] == null ? null : contents[i].clone();
        }
        return copy;
    }

    /** Show the change to whoever can see it; a failure here must not undo or hide a goods move. */
    private static void refresh(InventoryHolder holder) {
        try {
            update(holder);
        } catch (RuntimeException failure) {
            log.warn("ChestShop could not refresh an inventory after moving a trade's goods", failure);
        }
    }

    private static void update(InventoryHolder holder) {
        if (holder instanceof Player player) {
            player.updateInventory();
        } else if (holder instanceof BlockState blockState) {
            blockState.update();
        } else if (holder instanceof DoubleChest doubleChest) {
            update(InventoryUtil.getLeftSide(doubleChest, false));
            update(InventoryUtil.getRightSide(doubleChest, false));
        }
    }
}
