package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.services.EconomyService.SettleResult;
import io.paradaux.chestshop.services.GoodsTransfer.Placement;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.MarketSyncService;
import io.paradaux.chestshop.services.MetricsService;
import io.paradaux.chestshop.services.PostTradeReactions;
import io.paradaux.chestshop.services.SettledPurchasePublisher;
import io.paradaux.chestshop.services.StockCounterService;
import io.paradaux.chestshop.services.TradeContextFactory;
import io.paradaux.chestshop.services.TradeScheduler;
import io.paradaux.chestshop.services.TradeSettlement;
import io.paradaux.chestshop.services.TradeValidator;
import io.paradaux.chestshop.services.TransactionService;
import io.paradaux.hibernia.framework.i18n.Message;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.inventory.ItemStack;

/**
 * Thin orchestrator for a shop trade: it delegates the four lifecycle phases to focused
 * collaborators — context construction ({@link TradeContextFactory}), pre-trade validation +
 * messaging ({@link TradeValidator}), atomic goods+money settlement ({@link TradeSettlement}), and
 * the ChestShop-internal post-trade reactions ({@link PostTradeReactions}) — and sequences the
 * genuine cross-cutting hooks (stock counter, market sync, metrics, legacy-sign migration) at the
 * former MONITOR point. The god class this replaced owned all of the above inline
 * (chestshop/structure/0001); the public {@link TransactionService} contract is unchanged.
 *
 * <p>{@link #submit} runs a trade as a pipeline that hands off between the main thread and a worker
 * so no database round-trip happens on the main thread (PAR-590); {@link #process} is the same
 * trade run synchronously on the calling thread.
 */
@Singleton
@Slf4j
public class TransactionServiceImpl implements TransactionService {

    private static final ItemStack[] NO_GOODS = new ItemStack[0];

    /** What a shutdown that gave up waiting did with the goods a trade held, as the recovery log names it. */
    static final String RETURNED_TO_SOURCE = "RETURNED_TO_SOURCE";

    static final String DELIVERED = "DELIVERED";
    static final String HELD_FOR_REVIEW = "HELD_FOR_REVIEW";
    static final String PLACEMENT_FAILED = "PLACEMENT_FAILED";

    /** Whether a trade's money leg may still be sent to the ledger. */
    private enum MoneyLeg {
        /** Not sent yet. */
        NOT_STARTED,
        /** The money stage has it: the ledger has been asked, or is being asked. */
        STARTED,
        /** Given up before it was sent: it is never sent. */
        ABANDONED
    }

    /** One trade between its first and last stage: what each stage hands to the next. */
    private static final class Flight {
        final PendingTransaction pending;
        final Predicate<PendingTransaction> gate;
        final CompletableFuture<Boolean> result = new CompletableFuture<>();
        final UUID player;
        final TradeFlights.ShopKey shop;

        /** Names the trade in the recovery log; becomes the {@link Transaction}'s id and so the ledger dedup key. */
        final UUID tradeId = UUID.randomUUID();

        /** Which stage the trade is waiting for or running, as a {@code TradeRecoveryService} state. */
        volatile String state = TradeRecoveryService.ECONOMY_CHECK;

        MarketService.Owner marketOwner;
        volatile Transaction trade;
        MarketSyncService.SaleCapture capture;

        /** Whether the goods have been taken out of their source (they are then in {@link #held}, or placed). */
        volatile boolean goodsMoved;

        /**
         * The goods taken out of their source and not yet placed (ADT-232). Whoever places them first
         * claims them with {@code getAndSet(null)}, so they are placed exactly once, by the final stage
         * or by a shutdown that gave up waiting for it.
         */
        final AtomicReference<ItemStack[]> held = new AtomicReference<>();

        /** What the ledger answered, or {@code null} until the money stage has. */
        volatile SettleResult outcome;

        /**
         * Decides, once, whether the ledger is asked. The money stage claims it before it sends
         * anything; a shutdown that gave up waiting claims it to give the goods back. Whoever comes
         * second leaves the trade to the first, so the goods never go back while the money can still move.
         */
        final AtomicReference<MoneyLeg> moneyLeg = new AtomicReference<>(MoneyLeg.NOT_STARTED);

        Flight(PendingTransaction pending, Predicate<PendingTransaction> gate, TradeFlights.ShopKey shop) {
            this.pending = pending;
            this.gate = gate;
            this.player = pending.getClient().getUniqueId();
            this.shop = shop;
        }
    }

    private final TradeContextFactory contextFactory;
    private final TradeValidator validator;
    private final TradeSettlement settlement;
    private final PostTradeReactions postTrade;
    private final EconomyService economy;
    private final StockCounterService stockCounter;
    private final MarketSyncService market;
    private final MetricsService metrics;
    private final SettledPurchasePublisher purchases;
    private final TradeScheduler scheduler;
    private final Message message;
    private final TradeFlights flights;
    private final TradeRecoveryService recovery;

    /** The trades between their first and last stage, so a shutdown that times out can account for them. */
    private final Set<Flight> active = ConcurrentHashMap.newKeySet();

    @Inject
    public TransactionServiceImpl(
            TradeContextFactory contextFactory,
            TradeValidator validator,
            TradeSettlement settlement,
            PostTradeReactions postTrade,
            EconomyService economy,
            StockCounterService stockCounter,
            MarketSyncService market,
            MetricsService metrics,
            SettledPurchasePublisher purchases,
            TradeScheduler scheduler,
            Message message,
            TradeRecoveryService recovery) {
        this.contextFactory = contextFactory;
        this.validator = validator;
        this.settlement = settlement;
        this.postTrade = postTrade;
        this.economy = economy;
        this.stockCounter = stockCounter;
        this.market = market;
        this.metrics = metrics;
        this.purchases = purchases;
        this.scheduler = scheduler;
        this.message = message;
        this.recovery = recovery;
        this.flights = new TradeFlights(scheduler);
    }

    @Override
    public PendingTransaction prepare(Sign sign, Player player, Action action) {
        return contextFactory.prepare(sign, player, action);
    }

    @Override
    public PendingTransaction prepare(
            io.paradaux.chestshop.model.Account owner,
            Sign sign,
            Player player,
            Action action,
            org.bukkit.inventory.ItemStack selected,
            Integer requested) {
        return contextFactory.prepare(owner, sign, player, action, selected, requested);
    }

    @Override
    public PendingTransaction prepare(
            Sign sign, Player player, Action action, org.bukkit.inventory.ItemStack selected) {
        return contextFactory.prepare(sign, player, action, selected);
    }

    @Override
    public PendingTransaction prepare(
            Sign sign, Player player, Action action, org.bukkit.inventory.ItemStack selected, int amount) {
        return contextFactory.prepare(sign, player, action, selected, amount);
    }

    @Override
    public void validate(PendingTransaction ctx) {
        validator.validate(ctx);
    }

    @Override
    public void clearNotificationCooldowns(UUID playerUuid) {
        validator.clearNotificationCooldowns(playerUuid);
    }

    @Override
    public void process(Transaction event) {
        execute(event);
        react(event, () -> market.onTransaction(event));
    }

    /** The post-trade reactions, in registration order; {@code marketStep} is the market sync. */
    private void react(Transaction event, Runnable marketStep) {
        // Runs regardless of cancellation. The counter is sign decoration: by now the goods and
        // money have moved, so a failure in it must not skip the sale record and messages below.
        try {
            stockCounter.onTransaction(event);
        } catch (RuntimeException e) {
            log.warn("Could not update the stock counter after a trade", e);
        }

        if (event.isCancelled()) {
            return;
        }
        // Publish before optional cleanup/logging/messages: their failure cannot hide settled goods.
        // Observer failure must not interrupt the already committed trade's remaining reactions.
        try {
            purchases.publish(event);
        } catch (RuntimeException e) {
            log.warn("Could not publish the settled purchase notification", e);
        }
        postTrade.deleteEmptyShop(event); // was @HIGHEST EmptyShopDeleter

        // MONITOR reactions, in registration order.
        economy.migrateLegacyBusinessSign(event);
        marketStep.run(); // genuine market-DB sync — stays
        postTrade.logTransaction(event); // was @MONITOR TransactionLogger
        postTrade.sendTransactionMessages(event); // was @MONITOR TransactionMessageSender
        io.paradaux.chestshop.integration.LegacyCompatibility.afterTrade(event);
        metrics.onTransaction(event); // updates the /csmetrics transaction counters
    }

    @Override
    public void execute(Transaction event) {
        settlement.execute(event);
    }

    // ── the staged, off-main-thread trade ──────────────────────────────────────────────────────

    @Override
    public CompletableFuture<Boolean> submit(PendingTransaction prepared, Predicate<PendingTransaction> gate) {
        Player client = prepared.getClient();
        TradeFlights.ShopKey shop = TradeFlights.ShopKey.of(prepared.getSign().getLocation());
        Flight flight = new Flight(prepared, gate, shop);
        // Every accepted click is a trade of its own, run in click order per shop and per player (see
        // TradeFlights.enqueue); a player's clicks beyond TradeFlights.MAX_PER_PLAYER are dropped silently,
        // like the click throttle drops them.
        switch (flights.enqueue(client.getUniqueId(), shop, () -> begin(flight), () -> cancelBeforeStart(flight))) {
            case QUEUE_FULL:
                return CompletableFuture.completedFuture(false);
            case CLOSED:
                message.send(client, "chestshop.TRADE_FAILED");
                return CompletableFuture.completedFuture(false);
            default:
                return flight.result;
        }
    }

    /** Stage 1, main: the world checks, once every earlier trade of this player and shop has ended. */
    private void begin(Flight flight) {
        PendingTransaction prepared = flight.pending;
        active.add(flight);
        try {
            if (!LiveSession.isCurrent(prepared.getClient())) {
                finish(flight, false); // left while queued, even if back since: nothing has moved
                return;
            }
            validator.validateWorld(prepared, true);
            if (prepared.isCancelled()) {
                validator.reject(prepared);
                finish(flight, false);
            } else {
                flights.async(() -> economyStage(flight));
            }
        } catch (RuntimeException failure) {
            log.error("ChestShop could not start a trade", failure);
            finish(flight, false);
        }
    }

    /** A queued trade dropped before it started (shutdown, or its player quit): nothing moved. */
    private void cancelBeforeStart(Flight flight) {
        Player client = flight.pending.getClient();
        if (client.isOnline()) {
            message.send(client, "chestshop.TRADE_FAILED");
        }
        flight.result.complete(false);
    }

    @Override
    public void cancelQueuedTrades(UUID playerUuid) {
        flights.cancelQueued(playerUuid);
    }

    @Override
    public CompletableFuture<Boolean> validateStaged(PendingTransaction prepared) {
        Player client = prepared.getClient();
        UUID player = client.getUniqueId();
        switch (flights.tryBeginCheck(player)) {
            case PLAYER_BUSY:
                return CompletableFuture.completedFuture(false);
            case CLOSED:
                message.send(client, "chestshop.TRADE_FAILED");
                return CompletableFuture.completedFuture(false);
            default:
                break;
        }
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        try {
            validator.validateWorld(prepared, true);
            if (prepared.isCancelled()) {
                finishCheck(prepared, player, result);
            } else {
                flights.async(() -> checkEconomyStage(prepared, player, result));
            }
        } catch (RuntimeException failure) {
            log.error("ChestShop could not start a trade check", failure);
            prepared.setCancelled(PendingTransaction.TransactionOutcome.TRADE_FAILED);
            finishCheck(prepared, player, result);
        }
        return result;
    }

    /** The async half of {@link #validateStaged}: the same ledger checks a trade makes. */
    private void checkEconomyStage(PendingTransaction prepared, UUID player, CompletableFuture<Boolean> result) {
        try {
            validator.validateEconomy(prepared);
        } catch (Throwable failure) {
            log.warn("ChestShop trade check failed while checking the economy", failure);
            prepared.setCancelled(PendingTransaction.TransactionOutcome.TRADE_FAILED);
        }
        flights.main(() -> finishCheck(prepared, player, result));
    }

    /** The last, main-thread, step of {@link #validateStaged}: report a rejection, release the player, answer. */
    private void finishCheck(PendingTransaction prepared, UUID player, CompletableFuture<Boolean> result) {
        boolean valid = false;
        try {
            if (prepared.isCancelled()) {
                validator.reject(prepared);
            } else {
                // A player who left while the ledger was read has nobody to show the offer to.
                valid = LiveSession.isCurrent(prepared.getClient());
            }
        } catch (Throwable failure) {
            log.error("ChestShop trade check failed while reporting its result", failure);
        } finally {
            flights.endCheck(player);
            result.complete(valid);
        }
    }

    /** Stage 2, async: the ledger checks (owner account, funds) and the market's owner lookup. */
    private void economyStage(Flight flight) {
        try {
            validator.validateEconomy(flight.pending);
            if (!flight.pending.isCancelled()) {
                flight.marketOwner = market.resolveOwner(flight.pending);
            }
        } catch (Throwable failure) {
            log.warn("ChestShop trade failed while checking the economy", failure);
            flight.pending.setCancelled(PendingTransaction.TransactionOutcome.TRADE_FAILED);
        }
        flight.state = TradeRecoveryService.GOODS_PENDING;
        flights.main(() -> goodsStage(flight));
    }

    /** Stage 3, main: re-check the world, then take the goods out of their source and hold them. */
    private void goodsStage(Flight flight) {
        PendingTransaction pending = flight.pending;
        try {
            if (pending.isCancelled()) {
                validator.reject(pending);
                finish(flight, false);
                return;
            }
            if (!LiveSession.isCurrent(pending.getClient())) {
                // Left while the ledger was being read: nothing has moved, so there is nothing to undo.
                // That holds for a player who is back, too: the trade was prepared with what they
                // held in the session that ended.
                finish(flight, false);
                return;
            }
            if (pending.getClient().isDead()) {
                // Died while the ledger was being read: nothing has moved, and a dead player holds
                // nothing to trade with or to receive goods into.
                message.send(pending.getClient(), "chestshop.TRADE_FAILED");
                finish(flight, false);
                return;
            }
            validator.validateWorld(pending, false);
            if (pending.isCancelled()) {
                validator.reject(pending);
                finish(flight, false);
                return;
            }
            if (!flight.gate.test(pending)) {
                finish(flight, false);
                return;
            }

            Transaction trade = new Transaction(pending, pending.getSign(), flight.tradeId);
            flight.trade = trade;
            ItemStack[] held = settlement.takeGoods(trade);
            if (held == null) {
                message.send(pending.getClient(), "chestshop.TRADE_FAILED");
                finish(flight, false);
                return;
            }
            // From here the goods are in nobody's inventory: the ledger's answer decides who gets them.
            flight.held.set(held);
            flight.goodsMoved = true;
            flight.state = TradeRecoveryService.MONEY_IN_FLIGHT;

            // Everything the money leg and the market record need from Bukkit is read now, so the
            // next stage can run off the main thread.
            economy.prepareSettlement(trade);
            flight.capture = market.captureSale(trade, flight.marketOwner);
            flights.async(() -> moneyStage(flight));
        } catch (Throwable failure) {
            if (!flight.moneyLeg.compareAndSet(MoneyLeg.NOT_STARTED, MoneyLeg.ABANDONED)) {
                // The money stage has the trade: the ledger's answer decides who gets the goods, here
                // or at shutdown.
                log.error("ChestShop trade failed after its money stage started", failure);
                return;
            }
            log.error("ChestShop trade failed before the money moved", failure);
            returnQuietly(flight);
            finish(flight, false);
        }
    }

    /** Stage 4, async: settle the money, then record the sale. */
    private void moneyStage(Flight flight) {
        if (!flight.moneyLeg.compareAndSet(MoneyLeg.NOT_STARTED, MoneyLeg.STARTED)) {
            return; // a shutdown that gave up waiting has given the goods back: the money stays where it is
        }
        try {
            flight.outcome = settlement.settleMoney(flight.trade);
        } catch (Throwable failure) {
            // The ledger call reports a failure by its result; anything thrown past it says nothing
            // about whether the money moved, so the goods are neither delivered nor returned.
            log.error("ChestShop trade failed while settling the money", failure);
            flight.outcome = SettleResult.UNKNOWN;
        }
        if (flight.outcome == SettleResult.SETTLED) {
            try {
                market.recordSale(flight.capture, flight.trade);
            } catch (Throwable failure) {
                log.error("ChestShop could not record a settled sale", failure);
            }
        }
        flight.state = TradeRecoveryService.REACTIONS_PENDING;
        flights.main(() -> reactionStage(flight));
    }

    /**
     * Stage 5, main: the ledger's answer decides who gets the goods. Settled: deliver them. Refused:
     * give them back. Unknown: keep them out of both inventories and leave them to staff. Then the
     * post-trade reactions.
     */
    private void reactionStage(Flight flight) {
        Transaction trade = flight.trade;
        SettleResult outcome = flight.outcome;
        try {
            // Whoever is online for this player now is told, also if they left and came back meanwhile.
            Player client = LiveSession.of(trade.getClient());
            // Nothing is left to claim only if a shutdown that gave up waiting placed the goods, and then
            // no stage runs; the empty fallback keeps this stage total all the same.
            ItemStack[] held = Objects.requireNonNullElse(flight.held.getAndSet(null), NO_GOODS);
            if (outcome == SettleResult.SETTLED) {
                tellAboutPlacement(client, settlement.deliverGoods(trade, held));
            } else if (outcome == SettleResult.REFUSED) {
                Placement placement = settlement.returnGoods(trade, held);
                if (client != null) {
                    message.send(client, "chestshop.TRADE_FAILED");
                }
                tellAboutPlacement(client, placement);
            } else {
                settlement.holdForReview(trade, held);
                if (client != null) {
                    message.send(client, "chestshop.TRADE_UNDER_REVIEW");
                }
            }
            // A cancelled trade only refreshes the stock counter; a settled one runs them all.
            react(trade, () -> market.publishShop(flight.capture));
        } catch (Throwable failure) {
            log.error("ChestShop trade failed in its post-trade reactions", failure);
        } finally {
            finish(flight, outcome == SettleResult.SETTLED);
        }
    }

    /** Tell the client, if they are online ({@code client} is not null), about goods that did not fit where they belonged. */
    private void tellAboutPlacement(Player client, Placement placement) {
        if (client == null) {
            return;
        }
        if (placement.dropped() > 0) {
            message.send(client, "chestshop.TRADE_GOODS_DROPPED");
        }
        if (placement.recorded() > 0) {
            message.send(client, "chestshop.TRADE_GOODS_RECORDED");
        }
    }

    /** Give the held goods back to their source after a failure before the money was attempted. */
    private void returnQuietly(Flight flight) {
        ItemStack[] held = flight.held.getAndSet(null);
        if (held == null) {
            return;
        }
        try {
            settlement.returnGoods(flight.trade, held);
        } catch (Throwable failure) {
            log.error("ChestShop could not return the goods of a failed trade", failure);
        }
    }

    private void finish(Flight flight, boolean settled) {
        active.remove(flight);
        flights.end(flight.player, flight.shop);
        flight.result.complete(settled);
    }

    /**
     * Nothing will finish these trades, so place what they hold and leave the evidence behind: one
     * recovery row per trade, naming the stage it stopped in, what became of its goods and the ledger
     * dedup key its money leg uses.
     *
     * <p>Held goods follow the money as far as it is known. A trade whose money leg had not started
     * loses it here, for good, and its goods go back to their source. One the ledger has answered is
     * finished the way its last stage would have: delivered if it settled, returned if it was refused.
     * One the ledger was asked about and has not answered, or answered unclearly, keeps its goods out of
     * both inventories for staff, because the money may still move.
     *
     * <p>Runs on the disabling thread, so a money stage that is still running on a worker may finish
     * while this reads it; its trade is then recorded as unanswered, which is what it was.
     */
    private void recordUnfinished() {
        for (Flight flight : active) {
            boolean neverAsked = flight.moneyLeg.compareAndSet(MoneyLeg.NOT_STARTED, MoneyLeg.ABANDONED);
            SettleResult outcome = neverAsked ? null : flight.outcome;
            String disposition = placeHeldAtShutdown(flight, neverAsked, outcome);
            Transaction trade = flight.trade;
            Long txnId = trade == null ? null : trade.getSettlementTxnId();
            boolean moneySettled = outcome == SettleResult.SETTLED;
            if (disposition == null) {
                recovery.recordInFlight(
                        flight.tradeId, flight.state, flight.goodsMoved, moneySettled, flight.pending, txnId);
            } else {
                recovery.recordInFlight(
                        flight.tradeId,
                        flight.state,
                        flight.goodsMoved,
                        moneySettled,
                        flight.pending,
                        txnId,
                        disposition);
            }
        }
    }

    /**
     * @param neverAsked whether the money leg was given up before the ledger was asked
     * @param outcome what the ledger answered, or {@code null} if it has not
     * @return what became of the trade's held goods, or {@code null} if it held none
     */
    private String placeHeldAtShutdown(Flight flight, boolean neverAsked, SettleResult outcome) {
        ItemStack[] held = flight.held.getAndSet(null);
        if (held == null) {
            return null;
        }
        try {
            if (neverAsked || outcome == SettleResult.REFUSED) {
                settlement.returnGoods(flight.trade, held);
                return RETURNED_TO_SOURCE;
            }
            if (outcome == SettleResult.SETTLED) {
                settlement.deliverGoods(flight.trade, held);
                return DELIVERED;
            }
            settlement.holdForReview(flight.trade, held);
            return HELD_FOR_REVIEW;
        } catch (Throwable failure) {
            log.error("ChestShop could not place the held goods of a trade at shutdown", failure);
            return PLACEMENT_FAILED;
        }
    }

    @Override
    public boolean shutdown(long timeoutMillis) {
        boolean drained = flights.drain(timeoutMillis);
        if (!drained) {
            log.error(
                    "ChestShop shut down with {} trade(s) still in flight; their goods may have been taken"
                            + " without their money settling. Check the shop log and the ledger for the affected players.",
                    flights.inFlight());
            recordUnfinished();
        }
        scheduler.close();
        return drained;
    }
}
