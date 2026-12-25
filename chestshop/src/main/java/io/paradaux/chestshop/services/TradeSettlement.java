package io.paradaux.chestshop.services;

import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.services.EconomyService.SettleResult;
import io.paradaux.chestshop.services.GoodsTransfer.Placement;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

/**
 * The settlement of a validated trade: take the goods out of their source, settle the single
 * buyer→seller money leg, then let the ledger's answer decide who gets the goods — delivered to
 * their destination if the money moved, given back to the source if it was refused, held for staff
 * if the outcome is unknown (ADT-232, ADT-261). Extracted from TransactionServiceImpl
 * (chestshop/structure/0001); the goods mechanics live in {@link GoodsTransfer}.
 */
public interface TradeSettlement {

    /** The whole trade in one call: take, settle, then deliver, give back or hold. */
    void execute(Transaction event);

    /**
     * Only the first half of the goods leg: take the goods out of their source, atomically. Returns
     * the held goods, or {@code null} (the trade cancelled and the source untouched) if they could not
     * all be taken. <b>Main thread only.</b>
     */
    @Nullable
    ItemStack[] takeGoods(Transaction event);

    /**
     * Only the money leg: whether the ledger settled, refused or left the outcome unknown. It touches
     * no Bukkit state once {@code EconomyService#prepareSettlement} has run, so it may run off the main
     * thread.
     */
    SettleResult settleMoney(Transaction event);

    /** The money settled: deliver the held goods. <b>Main thread only.</b> */
    Placement deliverGoods(Transaction event, ItemStack[] held);

    /** Cancel the trade and give the held goods back to their source. <b>Main thread only.</b> */
    Placement returnGoods(Transaction event, ItemStack[] held);

    /**
     * Cancel the trade and write the held goods to the recovery log: the money's outcome is unknown, so
     * the goods may be neither delivered nor returned. <b>Main thread only.</b>
     */
    void holdForReview(Transaction event, ItemStack[] held);
}
