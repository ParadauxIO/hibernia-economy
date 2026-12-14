package io.paradaux.chestshop.services;

import io.paradaux.chestshop.model.PendingTransaction;

/**
 * Resizes a partial fill: when the buyer/shop can't afford, stock, or hold the full amount, scale
 * the stock + price down to what actually fits (cancelling if nothing does). Extracted from
 * TransactionServiceImpl (PAR-317).
 */
public interface PartialFillCalculator {

    /** Scale a BUY down to what the buyer can afford / the shop can stock / the buyer can hold. */
    void adjustBuy(PendingTransaction ctx);

    /** Scale a SELL down to what the shop can afford / the buyer can stock / the shop can hold. */
    void adjustSell(PendingTransaction ctx);

    /**
     * Only the money half of {@link #adjustBuy}: scale a BUY down to what the buyer can afford.
     * Reads the ledger and nothing from the world, so it may run off the main thread.
     */
    void adjustBuyEconomy(PendingTransaction ctx);

    /** Only the world half of {@link #adjustBuy}: what the shop can stock and the buyer can hold. Main thread. */
    void adjustBuyWorld(PendingTransaction ctx);

    /** Only the money half of {@link #adjustSell}: scale a SELL down to what the shop can afford. */
    void adjustSellEconomy(PendingTransaction ctx);

    /** Only the world half of {@link #adjustSell}: what the seller has and the shop can hold. Main thread. */
    void adjustSellWorld(PendingTransaction ctx);
}
