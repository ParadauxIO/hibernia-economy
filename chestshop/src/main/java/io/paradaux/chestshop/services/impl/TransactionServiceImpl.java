package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.services.EconomyService;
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
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;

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

    /** One trade between its first and last stage: what each stage hands to the next. */
    private static final class Flight {
        final PendingTransaction pending;
        final Predicate<PendingTransaction> gate;
        final CompletableFuture<Boolean> result = new CompletableFuture<>();
        final UUID player;
        final TradeFlights.ShopKey shop;

        MarketService.Owner marketOwner;
        Transaction trade;
        MarketSyncService.SaleCapture capture;
        boolean goodsMoved;
        boolean settled;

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
            Message message) {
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
        this.flights = new TradeFlights(scheduler);
    }

    @Override
    public PendingTransaction prepare(Sign sign, Player player, Action action) {
        return contextFactory.prepare(sign, player, action);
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
        switch (flights.tryBegin(client.getUniqueId(), shop)) {
            case PLAYER_BUSY:
                // The same player's earlier click is still being settled: drop this one silently,
                // as the click throttle does.
                return CompletableFuture.completedFuture(false);
            case SHOP_BUSY:
                message.send(client, "chestshop.TRADE_IN_PROGRESS");
                return CompletableFuture.completedFuture(false);
            case CLOSED:
                message.send(client, "chestshop.TRADE_FAILED");
                return CompletableFuture.completedFuture(false);
            default:
                break;
        }

        Flight flight = new Flight(prepared, gate, shop);
        try {
            // Stage 1, main: the world checks.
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
        return flight.result;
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
        flights.main(() -> goodsStage(flight));
    }

    /** Stage 3, main: re-check the world, then move the goods. */
    private void goodsStage(Flight flight) {
        PendingTransaction pending = flight.pending;
        try {
            if (pending.isCancelled()) {
                validator.reject(pending);
                finish(flight, false);
                return;
            }
            if (!pending.getClient().isOnline()) {
                // Left while the ledger was being read: nothing has moved, so there is nothing to undo.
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

            Transaction trade = new Transaction(pending, pending.getSign());
            flight.trade = trade;
            if (!settlement.moveGoods(trade)) {
                message.send(pending.getClient(), "chestshop.TRADE_FAILED");
                finish(flight, false);
                return;
            }
            flight.goodsMoved = true;

            // Everything the money leg and the market record need from Bukkit is read now, so the
            // next stage can run off the main thread.
            economy.prepareSettlement(trade);
            flight.capture = market.captureSale(trade, flight.marketOwner);
            flights.async(() -> moneyStage(flight));
        } catch (Throwable failure) {
            log.error("ChestShop trade failed before the money moved", failure);
            if (flight.goodsMoved) {
                reverseQuietly(flight);
            }
            finish(flight, false);
        }
    }

    /** Stage 4, async: settle the money, then record the sale. */
    private void moneyStage(Flight flight) {
        try {
            flight.settled = settlement.settleMoney(flight.trade);
            if (flight.settled) {
                market.recordSale(flight.capture, flight.trade);
            }
        } catch (Throwable failure) {
            // The ledger call reports failure by returning false; anything thrown past it means the
            // money did not move, so the goods are reversed like any other failed settlement.
            log.error("ChestShop trade failed while settling the money", failure);
        }
        flights.main(() -> reactionStage(flight));
    }

    /** Stage 5, main: reverse the goods if the money failed, else run the post-trade reactions. */
    private void reactionStage(Flight flight) {
        Transaction trade = flight.trade;
        try {
            if (!flight.settled) {
                settlement.reverseGoods(trade);
                Player client = trade.getClient();
                if (client.isOnline()) {
                    message.send(client, "chestshop.TRADE_FAILED");
                }
            }
            // A cancelled trade only refreshes the stock counter; a settled one runs them all.
            react(trade, () -> market.publishShop(flight.capture));
        } catch (Throwable failure) {
            log.error("ChestShop trade failed in its post-trade reactions", failure);
        } finally {
            finish(flight, flight.settled);
        }
    }

    private void reverseQuietly(Flight flight) {
        try {
            settlement.reverseGoods(flight.trade);
        } catch (Throwable failure) {
            log.error("ChestShop could not reverse the goods of a failed trade", failure);
        }
    }

    private void finish(Flight flight, boolean settled) {
        flights.end(flight.player, flight.shop);
        flight.result.complete(settled);
    }

    @Override
    public boolean shutdown(long timeoutMillis) {
        boolean drained = flights.drain(timeoutMillis);
        if (!drained) {
            log.error(
                    "ChestShop shut down with {} trade(s) still in flight; their goods may have moved without"
                            + " their money settling. Check the shop log and the ledger for the affected players.",
                    flights.inFlight());
        }
        scheduler.close();
        return drained;
    }
}
