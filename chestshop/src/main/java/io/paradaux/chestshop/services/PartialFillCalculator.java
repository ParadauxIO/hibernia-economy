package io.paradaux.chestshop.services;

import io.paradaux.chestshop.model.PendingTransaction;

/**
 * Resizes a partial fill: when the buyer/shop can't afford, stock, or hold the full amount, scale
 * the stock + price down to what actually fits (cancelling if nothing does). Extracted from
 * TransactionServiceImpl (PAR-317).
 */
public interface PartialFillCalculator {

    /**
     * The money half of a BUY's partial fill: scale a BUY down to what the buyer can afford.
     * Reads the ledger and nothing from the world, so it may run off the main thread.
     */
    void adjustBuyEconomy(PendingTransaction ctx);

    /** The world half of a BUY's partial fill: what the shop can stock and the buyer can hold. Main thread. */
    void adjustBuyWorld(PendingTransaction ctx);

    /** The money half of a SELL's partial fill: scale a SELL down to what the shop can afford. */
    void adjustSellEconomy(PendingTransaction ctx);

    /** The world half of a SELL's partial fill: what the seller has and the shop can hold. Main thread. */
    void adjustSellWorld(PendingTransaction ctx);
}
