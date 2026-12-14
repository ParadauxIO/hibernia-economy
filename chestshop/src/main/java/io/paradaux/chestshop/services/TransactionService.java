package io.paradaux.chestshop.services;

import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.Transaction;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;

/**
 * Owns a shop trade end to end: pre-trade validation ({@link #validate}), the atomic
 * goods+money settlement ({@link #execute}), and the post-trade reactions
 * ({@link #process}). This replaces ChestShop's old "Bukkit events as middleware"
 * design — a {@code PendingTransaction}/{@code Transaction} fanned out to ~20
 * priority-ordered listener classes coordinating through a mutable bag — with one
 * service whose steps are ordinary, ordered private methods (PAR-282). It is the
 * atomicity guarantee ADT-4 asked for, readable and unit-testable in one place.
 *
 * <p>The money leg settles directly through the Treasury ledger (a single
 * buyer→seller {@code TreasuryApi} transfer); the goods are reversed if it fails, so a
 * trade is all-or-nothing. Real clicks run through {@link #submit}, which keeps every database
 * call off the main thread (PAR-590). The genuine cross-cutting hooks (market-DB sync,
 * stock counter) and the cross-plugin {@code RestrictedSignService} access gate stay.
 */
public interface TransactionService {

    /**
     * Build the {@link PendingTransaction} for a shop interaction: resolve the owner
     * account, price the trade (honouring shift-sell-in-stacks / shift-sell-everything), and
     * assemble the stacked items + (virtual admin) shop inventory. Returns {@code null} — after
     * messaging the player — when the click can't become a trade. First step of the trade
     * lifecycle (prepare -> validate -> process -> execute); moved off the PlayerInteractListener
     * listener so the whole lifecycle lives in this service (PAR-299).
     */
    PendingTransaction prepare(Sign sign, Player player, Action action);

    /**
     * As {@link #prepare(Sign, Player, Action)} for a click whose owner account was already resolved off the
     * main thread, so the build reads no database. {@code selected} (a wildcard variation) and
     * {@code requested} (an explicit item count) may be {@code null}.
     */
    PendingTransaction prepare(
            io.paradaux.chestshop.model.Account owner,
            Sign sign,
            Player player,
            Action action,
            org.bukkit.inventory.ItemStack selected,
            Integer requested);

    /** Prepare an explicitly selected wildcard variation; reject items outside the sign pattern. */
    PendingTransaction prepare(Sign sign, Player player, Action action, org.bukkit.inventory.ItemStack selected);

    /**
     * Run a shop interaction through the pre-transaction validation steps, synchronously, mutating the
     * {@link PendingTransaction} context (cancelling it, or adjusting its stock/price)
     * as needed. The steps run in the exact order the former priority-ordered validators
     * fired; each self-guards on {@code isCancelled} where the original did.
     * {@code PartialTransactionModule} and the whole-amount {@code checkFundsAndStock}
     * are config-selected alternatives ({@code ALLOW_PARTIAL_TRANSACTIONS}).
     */
    void validate(PendingTransaction ctx);

    /**
     * The validation of {@link #validate}, staged like {@link #submit} so the ledger is never read on
     * the main thread: the world checks run now (main), the ledger checks on a worker, and the
     * result is delivered back on the main thread. Nothing moves. If the trade is rejected the
     * player is told why, exactly as {@link #validate} does. Call on the main thread with the result of
     * {@code prepare}; {@code prepared} is mutated (a partial fill resizes it) and is only safe to read
     * once the future completes.
     *
     * <p>Counts as in flight for shutdown, and a player has at most one check or trade in flight:
     * a call that would overlap another is dropped.
     *
     * @return completes on the main thread: {@code true} if the trade is valid and its client still
     *     online, {@code false} if it was rejected (and reported), dropped or never ran
     */
    CompletableFuture<Boolean> validateStaged(PendingTransaction prepared);

    /** A player quit: drop their trades that are queued but have not started (the running one finishes). */
    void cancelQueuedTrades(UUID playerUuid);

    /** Drop a player's notification-cooldown rows (called from PlayerConnectListener on quit). */
    void clearNotificationCooldowns(UUID playerUuid);

    /**
     * Run a prepared trade through every stage, keeping the database off the main thread. Call on the
     * main thread with the result of {@code prepare}; the trade is validated here, so do not
     * {@link #validate} it first.
     *
     * <ol>
     *   <li><b>main</b>: the world checks (sign, container, stock, space, permissions);
     *   <li><b>async</b>: the ledger checks (owner account, funds);
     *   <li><b>main</b>: the world checks again, since the world moves on while the ledger is
     *       read, then the goods move atomically ({@link GoodsTransfer});
     *   <li><b>async</b>: the money settles (transfer and sales tax) and the sale is recorded;
     *   <li><b>main</b>: if the money failed the goods are reversed, otherwise the post-trade
     *       reactions run in the order {@link #process} runs them.
     * </ol>
     *
     * Money never moves without goods, nor goods without money. Each accepted click is its own trade,
     * queued and run strictly in click order per shop and per player, so a trade validates against the
     * state its predecessors left; unrelated shops and players run in parallel. A player may have
     * {@code 8} trades waiting or running, a click beyond that is dropped silently like a throttled click. A player who quits before the goods move ends the trade quietly; one who quits while
     * the money is in flight is not reversed into (their inventory is already saved), the trade is
     * recorded for staff instead ({@code TradeRecoveryService}). So is every trade that is still
     * between its stages when {@link #shutdown} gives up waiting.
     *
     * @return completes on the main thread once the trade has finished: {@code true} if it settled,
     *     {@code false} if it was rejected, dropped or reversed
     */
    default CompletableFuture<Boolean> submit(PendingTransaction prepared) {
        return submit(prepared, trade -> true);
    }

    /**
     * As {@link #submit(PendingTransaction)}, with a {@code gate} that runs on the main thread after
     * the second world check and before the goods move, seeing the trade as it will settle (a
     * partial fill may have resized it). If it returns {@code false} nothing moves and the future
     * completes {@code false}; the gate reports to the player itself.
     */
    CompletableFuture<Boolean> submit(PendingTransaction prepared, Predicate<PendingTransaction> gate);

    /**
     * Plugin disable, on the main thread: refuse new trades and wait up to {@code timeoutMillis} for
     * those in flight, running their main-thread stages inline (the scheduler can no longer be
     * used), then release the workers.
     *
     * <p>If the time runs out, every trade still in flight gets a {@code TradeRecoveryService} row
     * (its state, trade id and ledger dedup key) so staff can reconcile it by hand.
     *
     * @return whether every trade finished in time
     */
    boolean shutdown(long timeoutMillis);

    /**
     * Run the post-transaction pipeline for a validated trade, in the former priority +
     * registration order: {@link #execute} the goods+money legs atomically (may cancel);
     * the stock counter refreshes regardless; then, only if the trade settled, the empty
     * shop is removed and the MONITOR reactions (legacy-sign migration, market sync, log,
     * messages, metrics) run.
     *
     * <p><b>Synchronous.</b> This does the ledger transfer and the market write on the calling
     * thread, which is the main thread for every real caller, so shop trades go through
     * {@link #submit} instead. It remains for callers that need the whole trade done when the call
     * returns.
     */
    void process(Transaction event);

    /**
     * Run a validated transaction to completion: move the goods, then settle the money —
     * reversing the goods if the (pre-validated, so exceptional) money leg fails, so the
     * trade is all-or-nothing.
     */
    void execute(Transaction event);
    /** Prepare a selected wildcard variation with an explicit item count, ignoring shift shortcuts. */
    PendingTransaction prepare(
            Sign sign, Player player, Action action, org.bukkit.inventory.ItemStack selected, int amount);
}
