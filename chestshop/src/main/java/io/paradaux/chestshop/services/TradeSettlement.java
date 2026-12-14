package io.paradaux.chestshop.services;

import io.paradaux.chestshop.model.Transaction;

/**
 * The all-or-nothing settlement of a validated trade: move the goods, then settle the single
 * buyer→seller money leg — reversing the goods if the (pre-validated, so exceptional) money leg
 * fails, so the trade is atomic. Extracted from TransactionServiceImpl (chestshop/structure/0001);
 * the goods mechanics live in {@link GoodsTransfer}.
 */
public interface TradeSettlement {

    /** Move the goods then settle the money leg, reversing the goods (and cancelling) if it fails. */
    void execute(Transaction event);

    /**
     * Only the goods leg of {@link #execute}, atomically. Returns {@code false} (the trade cancelled
     * and both inventories untouched) if the goods could not move in full. <b>Main thread only.</b>
     */
    boolean moveGoods(Transaction event);

    /**
     * Only the money leg of {@link #execute}: whether the ledger settled. It touches no Bukkit
     * state once {@code EconomyService#prepareSettlement} has run, so it may run off the main thread.
     */
    boolean settleMoney(Transaction event);

    /** Cancel the trade and put the goods back after a failed money leg. <b>Main thread only.</b> */
    void reverseGoods(Transaction event);
}
