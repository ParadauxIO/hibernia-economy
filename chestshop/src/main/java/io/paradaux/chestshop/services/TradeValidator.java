package io.paradaux.chestshop.services;

import io.paradaux.chestshop.model.PendingTransaction;
import java.util.UUID;

/**
 * Runs a shop interaction through the ordered pre-trade validation steps, mutating the
 * {@link PendingTransaction} (cancelling it, or adjusting its stock/price) as needed, then messages
 * the client (and, for full/out-of-stock, the owner) why a trade was cancelled. Extracted from
 * TransactionServiceImpl (chestshop/structure/0001). Partial fills are resized by
 * {@link PartialFillCalculator}.
 */
public interface TradeValidator {

    /** Run the ordered pre-trade validation steps, mutating and (on failure) messaging {@code ctx}. */
    void validate(PendingTransaction ctx);

    /**
     * The world half of {@link #validate}: everything that reads the sign, containers, the client's
     * inventory or permissions. <b>Main thread only.</b> Cancels {@code ctx} without messaging.
     *
     * @param firstPass {@code false} when re-checking after an asynchronous gap: the legacy
     *     pre-transaction event is not fired again, and the shop must still match what was priced
     */
    void validateWorld(PendingTransaction ctx, boolean firstPass);

    /**
     * The ledger half of {@link #validate}: the owner's account and both sides' funds. Reads no
     * Bukkit state, so it may run off the main thread. Cancels {@code ctx} without messaging.
     */
    void validateEconomy(PendingTransaction ctx);

    /** Tell the client (and owner) why a cancelled {@code ctx} was cancelled. <b>Main thread only.</b> */
    void reject(PendingTransaction ctx);

    /** Drop a player's notification-cooldown rows (called from PlayerConnectListener on quit). */
    void clearNotificationCooldowns(UUID playerUuid);
}
