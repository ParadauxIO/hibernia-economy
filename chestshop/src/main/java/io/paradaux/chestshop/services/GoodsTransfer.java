package io.paradaux.chestshop.services;

import io.paradaux.chestshop.model.Transaction;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

/**
 * The goods leg of a trade. The goods are taken out of their source first and held by the caller
 * while the money settles; the ledger's answer then decides whether they are delivered to their
 * destination or given back to the source (ADT-232). Everything here runs on the main thread.
 *
 * <p>Nothing is ever dropped silently: what cannot be placed where it belongs is dropped at the
 * client when the client is online and the goods are theirs, and otherwise written to
 * {@code trade_recovery} for staff, naming exactly which items are outstanding and for whom.
 */
public interface GoodsTransfer {

    /**
     * What became of the goods that did not fit where they belonged.
     *
     * @param dropped items dropped at the online client's feet
     * @param recorded items written to {@code trade_recovery} for staff
     */
    record Placement(int dropped, int recorded) {
        public static final Placement COMPLETE = new Placement(0, 0);
    }

    /**
     * Take the trade's goods out of their source: a buy takes them from the shop's container (an
     * unlimited admin shop makes them), a sell takes them from the client (an unlimited admin shop
     * is the destination, so there is no container to give them to later). All or nothing: on any
     * shortfall the source is restored and {@code null} is returned.
     *
     * @return the goods now held by the caller, or {@code null} if they could not all be taken
     */
    @Nullable
    ItemStack[] take(Transaction event);

    /**
     * The money settled: place the held goods at their destination, the client for a buy and the
     * shop's container for a sell (an unlimited admin shop keeps nothing).
     */
    Placement deliver(Transaction event, ItemStack[] held);

    /**
     * The money did not move: put the held goods back where {@link #take} found them. Returns what
     * it can and handles the rest as described on the interface.
     */
    Placement giveBack(Transaction event, ItemStack[] held);

    /**
     * The money may or may not have moved and the goods can go neither way: write the held goods to
     * {@code trade_recovery} for staff.
     */
    void retainForReview(Transaction event, ItemStack[] held);
}
