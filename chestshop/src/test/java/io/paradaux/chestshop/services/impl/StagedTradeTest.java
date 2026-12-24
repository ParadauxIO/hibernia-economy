package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.MarketSyncService;
import io.paradaux.chestshop.services.MetricsService;
import io.paradaux.chestshop.services.PostTradeReactions;
import io.paradaux.chestshop.services.RestrictedSignService;
import io.paradaux.chestshop.services.SettledPurchasePublisher;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.SignBreakService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.StockCounterService;
import io.paradaux.chestshop.services.TransactionService;
import io.paradaux.chestshop.support.ManualTradeScheduler;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import io.paradaux.hibernia.framework.i18n.Message;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.block.Container;
import org.bukkit.block.Sign;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The staged trade pipeline end to end: real preparation, validation, goods movement, partial-fill
 * sizing and settlement over MockBukkit inventories, with the ledger, market and post-trade
 * reactions as mocks, and a {@link ManualTradeScheduler} so the test decides when each stage runs.
 * Every ledger call is tagged with the stage it ran in, which is how the main-thread / worker split
 * is checked without any real threads or sleeps.
 */
class StagedTradeTest extends ServerTest {

    private ChestShopConfiguration config;
    private Sign sign;
    private org.mockbukkit.mockbukkit.entity.PlayerMock buyer;
    private Inventory chest;
    private ItemStack can;
    private EconomyService economy;
    private AccountService accounts;
    private ShopBlockService shops;
    private Message message;
    private TradeRecoveryService recovery;
    private PostTradeReactions postTrade;
    private StockCounterService stockCounter;
    private MarketSyncService market;
    private ManualTradeScheduler scheduler;
    private TransactionService transactions;
    private TradeContextFactoryImpl factory;
    private TradeValidatorImpl validator;
    private SettledPurchasePublisher purchases;
    private MetricsService metrics;
    private GoodsTransferImpl goods;

    /** Where the test currently is: "main" by default, "async" while it runs a worker stage. */
    private volatile String running = "main";

    /** Every ledger / market call, as {@code name@stage}. */
    private final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();

    private final Thread testThread = Thread.currentThread();

    @BeforeEach
    void wire() {
        config = TestConfigs.defaults();
        var world = server.addSimpleWorld("staged");
        var block = world.getBlockAt(0, 64, 0);
        block.setType(Material.OAK_SIGN);
        sign = (Sign) block.getState();
        sign.setLine(0, "Seller");
        sign.setLine(1, "2");
        sign.setLine(2, "B 10:S 6");
        sign.setLine(3, "carlton_dry*");
        sign.update();
        buyer = server.addPlayer("Buyer");
        buyer.teleport(sign.getLocation().clone());
        can = item(Material.PAPER, 5);
        can.editMeta(meta -> meta.displayName(Component.text("Can")));
        chest = chestWith(27, can.clone());

        var container = mock(Container.class);
        when(container.getInventory()).thenReturn(chest);
        shops = mock(ShopBlockService.class);
        when(shops.findConnectedContainer(any(Sign.class))).thenReturn(container);
        when(shops.liveContainer(any(Sign.class))).thenReturn(container);
        accounts = mock(AccountService.class);
        when(accounts.resolveAccount("Seller")).thenReturn(new Account("Seller", "Seller", UUID.randomUUID()));

        economy = mock(EconomyService.class);
        when(economy.isOwnerEconomicallyActive(anyBoolean())).thenReturn(true);
        when(economy.hasAccount(any())).thenAnswer(call -> record("hasAccount"));
        when(economy.hasFunds(any(), any())).thenAnswer(call -> record("hasFunds"));
        when(economy.getBalance(any())).thenReturn(new BigDecimal("1000"));
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> record("settle"));
        doAnswer(call -> record("prepareSettlement")).when(economy).prepareSettlement(any());

        message = mock(Message.class);
        var items = mock(ItemService.class);
        when(items.wildcardName(any())).thenReturn("carlton_dry_can");
        var signs = new SignService(config);
        var materials = new MaterialServiceImpl(config);
        var inventory = new InventoryServiceImpl(config, materials);
        var admin = mock(AdminBypassService.class);
        when(admin.has(any(), anyString())).thenReturn(true);
        recovery = mock(TradeRecoveryService.class);
        postTrade = mock(PostTradeReactions.class);
        stockCounter = mock(StockCounterService.class);
        market = mock(MarketSyncService.class);
        when(market.captureSale(any(), any())).thenAnswer(call -> {
            record("captureSale");
            return new MarketSyncService.SaleCapture(null, null, null, null, null, false);
        });
        doAnswer(call -> record("recordSale")).when(market).recordSale(any(), any());
        doAnswer(call -> record("publishShop")).when(market).publishShop(any());

        factory = new TradeContextFactoryImpl(accounts, message, items, config, signs, shops, inventory);
        var validator = new TradeValidatorImpl(
                economy,
                accounts,
                mock(SignBreakService.class),
                message,
                items,
                config,
                signs,
                inventory,
                admin,
                mock(RestrictedSignService.class),
                new PartialFillCalculatorImpl(economy, inventory, materials, config),
                shops);
        purchases = mock(SettledPurchasePublisher.class);
        metrics = mock(MetricsService.class);
        goods = new GoodsTransferImpl(inventory, config, recovery);
        this.validator = validator;
        scheduler = ManualTradeScheduler.manual();
        transactions = rewire(scheduler);
    }

    private TransactionService rewire(ManualTradeScheduler withScheduler) {
        return new TransactionServiceImpl(
                factory,
                validator,
                new TradeSettlementImpl(economy, goods),
                postTrade,
                economy,
                stockCounter,
                market,
                metrics,
                purchases,
                withScheduler,
                message,
                recovery);
    }

    private boolean record(String name) {
        calls.add(name + "@" + (Thread.currentThread() == testThread ? running : "async"));
        return true;
    }

    private void worker() {
        running = "async";
        try {
            assertThat(scheduler.runAsync()).as("a worker stage was queued").isTrue();
        } finally {
            running = "main";
        }
    }

    private void tick() {
        assertThat(scheduler.runMain()).as("a main-thread stage was queued").isTrue();
    }

    private PendingTransaction buy() {
        return buy(buyer, sign);
    }

    private PendingTransaction buy(Player who, Sign at) {
        var trade = factory.prepare(at, who, Action.RIGHT_CLICK_BLOCK, can, 2);
        assertThat(trade).isNotNull();
        return trade;
    }

    private PendingTransaction sell() {
        var trade = factory.prepare(sign, buyer, Action.LEFT_CLICK_BLOCK, can, 2);
        assertThat(trade).isNotNull();
        return trade;
    }

    private static int count(Inventory inventory, ItemStack sample) {
        int count = 0;
        for (ItemStack item : inventory.getStorageContents()) {
            if (item != null && item.isSimilar(sample)) count += item.getAmount();
        }
        return count;
    }

    // ── happy paths ────────────────────────────────────────────────────────────────────────────

    @Test
    void aBuyReadsTheLedgerOnAWorkerMovesGoodsOnTheMainThreadAndSettlesOnAWorker() {
        CompletableFuture<Boolean> result = transactions.submit(buy());

        // Stage 1 (main): only the world was looked at. Nothing has touched the ledger or the goods.
        assertThat(calls).isEmpty();
        assertThat(result).isNotDone();
        assertThat(scheduler.pendingAsync()).isEqualTo(1);
        assertThat(count(buyer.getInventory(), can)).isZero();

        // Stage 2 (async): the ledger checks.
        worker();
        assertThat(calls).containsExactly("hasAccount@async", "hasFunds@async");
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(result).isNotDone();

        // Stage 3 (main): the goods move; the money has not.
        tick();
        assertThat(count(buyer.getInventory(), can)).isEqualTo(2);
        assertThat(count(chest, can)).isEqualTo(3);
        assertThat(calls).doesNotContain("settle@async").doesNotContain("settle@main");
        assertThat(calls).contains("prepareSettlement@main", "captureSale@main");

        // Stage 4 (async): the money settles and the sale is recorded.
        worker();
        assertThat(calls).contains("settle@async", "recordSale@async");
        assertThat(result).isNotDone();

        // Stage 5 (main): the reactions.
        tick();
        assertThat(result).isCompletedWithValue(true);
        assertThat(calls).contains("publishShop@main");
        verify(postTrade).sendTransactionMessages(any(Transaction.class));
        verify(stockCounter).onTransaction(any(Transaction.class));
        assertThat(calls).noneMatch(call -> call.startsWith("settle@main") || call.startsWith("recordSale@main"));
        assertThat(scheduler.pendingAsync() + scheduler.pendingMain()).isZero();
    }

    @Test
    void aSellAlsoKeepsTheLedgerOffTheMainThread() {
        buyer.getInventory().addItem(can.clone());

        CompletableFuture<Boolean> result = transactions.submit(sell());
        worker();
        tick();
        assertThat(count(buyer.getInventory(), can)).isEqualTo(3);
        assertThat(count(chest, can)).isEqualTo(7);
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        assertThat(calls).contains("hasFunds@async", "settle@async", "recordSale@async");
        assertThat(calls).noneMatch(call -> call.endsWith("@main") && call.startsWith("has"));
        assertThat(calls).noneMatch(call -> call.startsWith("settle") && call.endsWith("@main"));
    }

    @Test
    void thePostTradeReactionsRunInTheOrderTheSynchronousPipelineRunsThem() {
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        var order = org.mockito.Mockito.inOrder(stockCounter, purchases, postTrade, economy, market, metrics);
        order.verify(stockCounter).onTransaction(any(Transaction.class));
        order.verify(purchases).publish(any(Transaction.class));
        order.verify(postTrade).deleteEmptyShop(any(Transaction.class));
        order.verify(economy).migrateLegacyBusinessSign(any(Transaction.class));
        order.verify(market).publishShop(any());
        order.verify(postTrade).logTransaction(any(Transaction.class));
        order.verify(postTrade).sendTransactionMessages(any(Transaction.class));
        order.verify(metrics).onTransaction(any(Transaction.class));
    }

    @Test
    void aFailingStockCounterOrObserverDoesNotHideTheSettledTradeFromTheRestOfTheReactions() {
        org.mockito.Mockito.doThrow(new IllegalStateException("counter"))
                .when(stockCounter)
                .onTransaction(any());
        org.mockito.Mockito.doThrow(new IllegalStateException("observer"))
                .when(purchases)
                .publish(any());
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        verify(postTrade).sendTransactionMessages(any(Transaction.class));
        verify(metrics).onTransaction(any(Transaction.class));
    }

    // ── failures ───────────────────────────────────────────────────────────────────────────────

    @Test
    void aFailedMoneyLegPutsTheGoodsBackOnTheMainThread() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return false;
        });
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        assertThat(count(buyer.getInventory(), can)).isEqualTo(2);
        worker();
        assertThat(result).isNotDone();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(5);
        verify(recovery, never()).record(any(), any());
        assertThat(calls).doesNotContain("recordSale@async");
        verify(postTrade, never()).sendTransactionMessages(any());
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
    }

    @Test
    void aReversalThatCannotCompleteIsRecordedForStaffNotDropped() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return false;
        });
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        worker();
        // While the money was in flight the shop filled up, so the goods have nowhere to go back to.
        chest.clear();
        chest.addItem(new ItemStack(Material.DIAMOND, 64 * 27));
        tick();

        assertThat(result).isCompletedWithValue(false);
        var failed = org.mockito.ArgumentCaptor.forClass(Transaction.class);
        verify(recovery).record(failed.capture(), org.mockito.ArgumentMatchers.isNull());
        assertThat(failed.getValue().getStock()[0].getAmount()).isEqualTo(2);
        assertThat(failed.getValue().isCancelled()).isTrue();
    }

    @Test
    void stockThatVanishesBetweenTheStagesAbortsBeforeAnyMoneyOrGoodsMove() {
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        // Someone emptied the shop while the ledger was being read.
        chest.clear();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(calls).noneMatch(call -> call.startsWith("settle"));
        assertThat(calls).doesNotContain("prepareSettlement@main");
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.NOT_ENOUGH_STOCK"));
        assertThat(scheduler.pendingAsync()).isZero();
    }

    @Test
    void aSignBrokenBetweenTheStagesEndsTheTradeBeforeAnythingMoves() {
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        sign.getBlock().setType(Material.AIR);
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(5);
        assertThat(calls).noneMatch(call -> call.startsWith("settle"));
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.INVALID_SHOP_DETECTED"));
    }

    @Test
    void goodsThatCannotMoveInFullEndTheTradeBeforeAnyMoneyMoves() {
        var settlement = org.mockito.Mockito.spy(new TradeSettlementImpl(economy, goods));
        org.mockito.Mockito.doReturn(false).when(settlement).moveGoods(any());
        transactions = new TransactionServiceImpl(
                factory,
                validator,
                settlement,
                postTrade,
                economy,
                stockCounter,
                market,
                metrics,
                purchases,
                scheduler,
                message,
                recovery);
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(calls).noneMatch(call -> call.startsWith("settle"));
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
    }

    @Test
    void aFailureAfterTheGoodsMovedPutsThemBackInsteadOfLeavingThemHalfTraded() {
        doAnswer(call -> {
                    throw new IllegalStateException("could not read the item name");
                })
                .when(economy)
                .prepareSettlement(any());
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(5);
        assertThat(calls).noneMatch(call -> call.startsWith("settle"));
    }

    @Test
    void aMoneyStageThatThrowsIsTreatedAsAFailedSettlementAndTheGoodsAreReversed() {
        when(economy.settle(any(), any(), any(), any())).thenThrow(new IllegalStateException("db down"));
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(5);
    }

    @Test
    void aBuyerWhoCannotAffordItIsToldAfterTheLedgerCheckAndNothingMoves() {
        when(economy.hasFunds(any(), any())).thenAnswer(call -> {
            record("hasFunds");
            return false;
        });
        when(economy.getBalance(any())).thenReturn(BigDecimal.ZERO);
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        assertThat(calls).contains("hasFunds@async");
        assertThat(result).isNotDone();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.NOT_ENOUGH_MONEY"));
    }

    @Test
    void aLedgerThatCannotBeReachedRejectsTheTradeInsteadOfGuessing() {
        when(economy.hasFunds(any(), any())).thenThrow(new IllegalStateException("db down"));
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
    }

    @Test
    void aClosedFirmWalletIsRefusedByTheLedgerStage() {
        when(economy.isClosedBusinessAccount(any())).thenAnswer(call -> record("isClosedBusinessAccount"));
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();

        assertThat(calls).contains("isClosedBusinessAccount@async");
        assertThat(result).isCompletedWithValue(false);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.SHOP_ACCOUNT_CLOSED"));
    }

    // ── concurrency ────────────────────────────────────────────────────────────────────────────

    /** Run one queued trade through all four hand-offs. */
    private void runTradeToTheEnd() {
        worker();
        tick();
        worker();
        tick();
    }

    private void stockTheChestWith(int cans) {
        chest.clear();
        ItemStack stock = can.clone();
        stock.setAmount(cans);
        chest.addItem(stock);
    }

    @Test
    void rapidClicksByOnePlayerAreSequentialTradesWithExactTotals() {
        stockTheChestWith(8);
        List<CompletableFuture<Boolean>> results = new java.util.ArrayList<>();
        for (int click = 0; click < 4; click++) results.add(transactions.submit(buy()));

        // Only the first click is running; the others wait their turn instead of being dropped.
        assertThat(scheduler.pendingAsync()).isEqualTo(1);
        assertThat(results).allSatisfy(r -> assertThat(r).isNotDone());
        for (int trade = 0; trade < 4; trade++) {
            assertThat(calls.stream().filter(c -> c.startsWith("settle")).count())
                    .isEqualTo(trade);
            assertThat(scheduler.pendingAsync()).isEqualTo(1);
            runTradeToTheEnd();
            assertThat(results.get(trade)).isCompletedWithValue(true);
            assertThat(count(buyer.getInventory(), can)).isEqualTo(2 * (trade + 1));
        }

        assertThat(count(chest, can)).isZero();
        assertThat(calls.stream().filter(c -> c.startsWith("settle")).count()).isEqualTo(4);
        verify(message, never()).send(any(CommandSender.class), anyString());
    }

    @Test
    void twoPlayersAtOneShopSettleInClickOrderAndTheLaterOneNeverOversells() {
        TestConfigs.with(config, "allowPartialTransactions", false); // the second click is not shrunk to fit
        Player other = server.addPlayer("Other");
        other.teleport(sign.getLocation().clone());
        stockTheChestWith(3);

        CompletableFuture<Boolean> first = transactions.submit(buy());
        CompletableFuture<Boolean> second = transactions.submit(buy(other, sign));
        assertThat(scheduler.pendingAsync()).isEqualTo(1); // only the first trade is moving

        runTradeToTheEnd();
        assertThat(first).isCompletedWithValue(true);
        // The second trade now checks the shop as the first left it: one can, not the two it wants.
        assertThat(scheduler.pendingAsync()).isZero();
        assertThat(second).isCompletedWithValue(false);
        verify(message).send(eq((CommandSender) other), eq("chestshop.NOT_ENOUGH_STOCK"));
        assertThat(count(buyer.getInventory(), can)).isEqualTo(2);
        assertThat(count(other.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(1);
    }

    @Test
    void twoPlayersAtOneShopWithEnoughStockBothSettleInOrder() {
        Player other = server.addPlayer("Other");
        other.teleport(sign.getLocation().clone());
        stockTheChestWith(4);

        CompletableFuture<Boolean> first = transactions.submit(buy());
        CompletableFuture<Boolean> second = transactions.submit(buy(other, sign));
        runTradeToTheEnd();
        assertThat(first).isCompletedWithValue(true);
        assertThat(second).isNotDone();
        runTradeToTheEnd();

        assertThat(second).isCompletedWithValue(true);
        assertThat(count(buyer.getInventory(), can)).isEqualTo(2);
        assertThat(count(other.getInventory(), can)).isEqualTo(2);
        assertThat(count(chest, can)).isZero();
    }

    @Test
    void tradesAtUnrelatedShopsByDifferentPlayersRunInParallel() {
        Player other = server.addPlayer("Other");
        var otherBlock = sign.getWorld().getBlockAt(0, 64, 2);
        otherBlock.setType(Material.OAK_SIGN);
        var otherSign = (Sign) otherBlock.getState();
        otherSign.setLine(0, "Seller");
        otherSign.setLine(1, "2");
        otherSign.setLine(2, "B 10:S 6");
        otherSign.setLine(3, "carlton_dry*");
        otherSign.update();
        other.teleport(otherSign.getLocation().clone());

        var first = transactions.submit(buy());
        var second = transactions.submit(buy(other, otherSign));

        assertThat(scheduler.pendingAsync()).isEqualTo(2);
        assertThat(first).isNotDone();
        assertThat(second).isNotDone();
    }

    @Test
    void aPlayerCannotQueueMoreThanEightTradesAndTheExtraClickIsDroppedSilently() {
        List<CompletableFuture<Boolean>> queued = new java.util.ArrayList<>();
        for (int click = 0; click < 8; click++) queued.add(transactions.submit(buy()));

        CompletableFuture<Boolean> ninth = transactions.submit(buy());

        assertThat(ninth).isCompletedWithValue(false);
        assertThat(queued).allSatisfy(r -> assertThat(r).isNotDone());
        verify(message, never()).send(any(CommandSender.class), anyString());
    }

    @Test
    void aPlayerWhoQuitsLosesTheirQueuedTradesButTheRunningOneFinishesQuietly() {
        var first = transactions.submit(buy());
        var second = transactions.submit(buy());
        var third = transactions.submit(buy());
        buyer.disconnect();

        transactions.cancelQueuedTrades(buyer.getUniqueId());

        assertThat(second).isCompletedWithValue(false);
        assertThat(third).isCompletedWithValue(false);
        assertThat(first).isNotDone();
        worker();
        tick();
        assertThat(first).isCompletedWithValue(false); // they left while the ledger was read
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(5);
        assertThat(scheduler.pendingAsync()).isZero();
        verify(message, never()).send(any(CommandSender.class), anyString());
    }

    @Test
    void aQueuedTradeWhoseClientLeftBeforeItsTurnEndsWithoutTouchingAnything() {
        var first = transactions.submit(buy());
        var second = transactions.submit(buy());
        buyer.disconnect(); // no cancelQueuedTrades: the quit event was missed
        worker();
        tick();

        assertThat(first).isCompletedWithValue(false);
        assertThat(second).isCompletedWithValue(false);
        assertThat(count(chest, can)).isEqualTo(5);
        assertThat(calls).noneMatch(call -> call.startsWith("settle"));
    }

    @Test
    void shutdownCancelsQueuedTradesTellingThePlayerAndOnlyTheRunningOneIsRecorded() {
        var running = transactions.submit(buy()); // stuck in its ledger check
        var queuedOne = transactions.submit(buy());
        var queuedTwo = transactions.submit(buy());

        assertThat(transactions.shutdown(50)).isFalse();

        assertThat(running).isNotDone();
        assertThat(queuedOne).isCompletedWithValue(false);
        assertThat(queuedTwo).isCompletedWithValue(false);
        verify(message, org.mockito.Mockito.times(2)).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
        verify(recovery, org.mockito.Mockito.times(1))
                .recordInFlight(any(), anyString(), anyBoolean(), anyBoolean(), any(), any());
        assertThat(count(chest, can)).isEqualTo(5);
    }

    @Test
    void aTradeSubmittedWhileOthersAreQueuedStillWaitsItsTurnAfterAShopFreesUp() {
        Player other = server.addPlayer("Other");
        other.teleport(sign.getLocation().clone());
        stockTheChestWith(8);
        var a1 = transactions.submit(buy());
        var b1 = transactions.submit(buy(other, sign));
        var a2 = transactions.submit(buy());

        runTradeToTheEnd();
        assertThat(a1).isCompletedWithValue(true);
        runTradeToTheEnd();
        assertThat(b1).isCompletedWithValue(true);
        assertThat(a2).isNotDone();
        runTradeToTheEnd();

        assertThat(a2).isCompletedWithValue(true);
        assertThat(count(buyer.getInventory(), can)).isEqualTo(4);
        assertThat(count(other.getInventory(), can)).isEqualTo(2);
    }

    @Test
    void aRejectedTradeReleasesItsPlayerAndShop() {
        chest.clear();
        var trade = factory.prepare(sign, buyer, Action.RIGHT_CLICK_BLOCK, can, 2);
        assertThat(trade).isNotNull();
        assertThat(transactions.submit(trade)).isCompletedWithValue(false); // out of stock, stage 1
        chest.addItem(can.clone());

        assertThat(transactions.submit(buy())).isNotDone();
    }

    // ── the player leaving ─────────────────────────────────────────────────────────────────────

    @Test
    void aPlayerWhoQuitsBeforeTheGoodsMoveEndsTheTradeQuietly() {
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        buyer.disconnect();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(chest, can)).isEqualTo(5);
        assertThat(calls).noneMatch(call -> call.startsWith("settle"));
        assertThat(scheduler.pendingAsync()).isZero();
        verify(recovery, never()).record(any(), any());
    }

    @Test
    void aPlayerWhoQuitsWhileTheMoneyIsInFlightIsNotReversedIntoAndTheTradeIsRecorded() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return false;
        });
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        assertThat(count(buyer.getInventory(), can)).isEqualTo(2);
        buyer.disconnect(); // their inventory is saved as it stands, with the goods in it
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        verify(recovery).record(any(Transaction.class), org.mockito.ArgumentMatchers.isNull());
        // Neither side was touched again: no duplicated or destroyed goods.
        assertThat(count(buyer.getInventory(), can)).isEqualTo(2);
        assertThat(count(chest, can)).isEqualTo(3);
    }

    @Test
    void aPlayerWhoQuitsAfterTheMoneySettledStillGetsTheTradeCompleted() {
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        buyer.disconnect();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        verify(recovery, never()).record(any(), any());
        assertThat(calls).contains("publishShop@main");
    }

    // ── shutdown ───────────────────────────────────────────────────────────────────────────────

    @Test
    void disablingDrainsATradeThatIsMidWayRunningItsMainThreadStagesInline() {
        scheduler = ManualTradeScheduler.withWorker();
        transactions = rewire(scheduler);
        CompletableFuture<Boolean> result = transactions.submit(buy());
        // The plugin is disabled with the trade between stages: the Bukkit scheduler will never run
        // its next tick, so the goods and reaction stages can only run in the drain, on this thread.
        scheduler.disableMain();

        boolean drained = transactions.shutdown(10_000);

        assertThat(drained).isTrue();
        assertThat(result).isCompletedWithValue(true);
        assertThat(count(buyer.getInventory(), can)).isEqualTo(2);
        assertThat(count(chest, can)).isEqualTo(3);
        assertThat(calls).contains("hasFunds@async", "settle@async", "recordSale@async", "publishShop@main");
        verify(postTrade).sendTransactionMessages(any(Transaction.class));
        assertThat(scheduler.isClosed()).isTrue();
    }

    @Test
    void disablingDrainsATradeWhoseMoneyFailedByReversingItsGoods() {
        scheduler = ManualTradeScheduler.withWorker();
        transactions = rewire(scheduler);
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return false;
        });
        CompletableFuture<Boolean> result = transactions.submit(buy());
        scheduler.disableMain();

        boolean drained = transactions.shutdown(10_000);

        assertThat(drained).isTrue();
        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(5);
    }

    @Test
    void aTradeSubmittedAfterShutdownIsRefusedAndNothingMoves() {
        transactions.shutdown(100);

        CompletableFuture<Boolean> result = transactions.submit(buy());

        assertThat(result).isCompletedWithValue(false);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(calls).isEmpty();
    }

    @Test
    void aTradeThatCannotFinishInTimeIsReportedNotWaitedOnForever() {
        var stuck = transactions.submit(buy()); // its worker stage is never run

        boolean drained = transactions.shutdown(100);

        assertThat(drained).isFalse();
        assertThat(stuck).isNotDone();
    }

    // ── failure and reporting paths of the stages ──────────────────────────────────────────────

    @Test
    void aTradeRejectedByTheFirstWorldCheckIsReportedToThePlayerImmediately() {
        chest.clear();

        CompletableFuture<Boolean> result = transactions.submit(buy());

        assertThat(result).isCompletedWithValue(false);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.NOT_ENOUGH_STOCK"));
        assertThat(scheduler.pendingAsync()).isZero();
    }

    @Test
    void aWorldCheckThatThrowsEndsTheTradeAndFreesThePlayerAndTheShop() {
        validator = org.mockito.Mockito.spy(validator);
        org.mockito.Mockito.doThrow(new IllegalStateException("sign unreadable"))
                .when(validator)
                .validateWorld(any(), eq(true));
        transactions = rewire(scheduler);

        CompletableFuture<Boolean> result = transactions.submit(buy());

        assertThat(result).isCompletedWithValue(false);
        assertThat(scheduler.pendingAsync()).isZero();
        assertThat(count(buyer.getInventory(), can)).isZero();
        org.mockito.Mockito.doCallRealMethod().when(validator).validateWorld(any(), eq(true));
        assertThat(transactions.submit(buy())).isNotDone(); // the player and the shop are free again
    }

    @Test
    void aLedgerCheckThatThrowsPastTheValidatorRejectsTheTradeAsFailed() {
        validator = org.mockito.Mockito.spy(validator);
        org.mockito.Mockito.doThrow(new IllegalStateException("pool exhausted"))
                .when(validator)
                .validateEconomy(any());
        transactions = rewire(scheduler);

        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
        assertThat(count(buyer.getInventory(), can)).isZero();
        verify(market, never()).captureSale(any(), any());
    }

    @Test
    void theMarketsOwnerLookupRunsOnlyForATradeThatPassedTheLedgerCheckAndFeedsTheSale() {
        var owner = new io.paradaux.chestshop.services.MarketService.Owner(7, "BUSINESS", 3, null, false);
        when(market.resolveOwner(any())).thenAnswer(call -> {
            record("resolveOwner");
            return owner;
        });
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        assertThat(calls).contains("resolveOwner@async");
        tick();

        verify(market).captureSale(any(Transaction.class), org.mockito.ArgumentMatchers.same(owner));
        worker();
        tick();
        assertThat(result).isCompletedWithValue(true);
    }

    @Test
    void aTradeTheLedgerRefusedNeverBothersTheMarketsOwnerLookup() {
        when(economy.hasFunds(any(), any())).thenReturn(false);
        when(economy.getBalance(any())).thenReturn(BigDecimal.ZERO);
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        verify(market, never()).resolveOwner(any());
    }

    @Test
    void anOwnerLookupThatThrowsRejectsTheTradeBeforeAnythingMoves() {
        when(market.resolveOwner(any())).thenThrow(new IllegalStateException("registry down"));
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(5);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
    }

    @Test
    void goodsThatNeverMovedBecauseTheMoveThrewAreNotReversed() {
        var settlement = org.mockito.Mockito.spy(new TradeSettlementImpl(economy, goods));
        org.mockito.Mockito.doThrow(new IllegalStateException("inventory gone"))
                .when(settlement)
                .moveGoods(any());
        transactions = new TransactionServiceImpl(
                factory,
                validator,
                settlement,
                postTrade,
                economy,
                stockCounter,
                market,
                metrics,
                purchases,
                scheduler,
                message,
                recovery);
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        verify(settlement, never()).reverseGoods(any());
        assertThat(count(chest, can)).isEqualTo(5);
        assertThat(calls).noneMatch(call -> call.startsWith("settle"));
    }

    @Test
    void aPlayerWhoQuitDuringTheMoneyStageIsNotToldTheTradeFailed() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return false;
        });
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        buyer.disconnect();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        verify(message, never()).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
    }

    @Test
    void theLegacyAddOnHookFiresOnlyForATradeThatSettled() {
        try (var legacy = org.mockito.Mockito.mockStatic(io.paradaux.chestshop.integration.LegacyCompatibility.class)) {
            CompletableFuture<Boolean> settled = transactions.submit(buy());
            worker();
            tick();
            worker();
            tick();
            assertThat(settled).isCompletedWithValue(true);
            legacy.verify(() -> io.paradaux.chestshop.integration.LegacyCompatibility.afterTrade(any()));

            when(economy.settle(any(), any(), any(), any())).thenReturn(false);
            CompletableFuture<Boolean> failed = transactions.submit(buy());
            worker();
            tick();
            worker();
            tick();
            assertThat(failed).isCompletedWithValue(false);
            legacy.verify(() -> io.paradaux.chestshop.integration.LegacyCompatibility.afterTrade(any()));
        }
    }

    @Test
    void aValidationWhoseWorldCheckThrowsIsRejectedAndReleasesThePlayer() {
        validator = org.mockito.Mockito.spy(validator);
        org.mockito.Mockito.doThrow(new IllegalStateException("sign unreadable"))
                .when(validator)
                .validateWorld(any(), eq(true));
        transactions = rewire(scheduler);

        CompletableFuture<Boolean> result = transactions.validateStaged(buy());

        assertThat(result).isCompletedWithValue(false);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
        org.mockito.Mockito.doCallRealMethod().when(validator).validateWorld(any(), eq(true));
        assertThat(transactions.validateStaged(buy())).isNotDone();
    }

    @Test
    void aValidationWhoseLedgerCheckThrowsPastTheValidatorIsRejectedAsFailed() {
        validator = org.mockito.Mockito.spy(validator);
        org.mockito.Mockito.doThrow(new IllegalStateException("pool exhausted"))
                .when(validator)
                .validateEconomy(any());
        transactions = rewire(scheduler);

        CompletableFuture<Boolean> result = transactions.validateStaged(buy());
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
    }

    @Test
    void aSettlementTheLedgerAlreadyNumberedIsRecordedWithItsTransactionId() {
        var seen = new java.util.concurrent.atomic.AtomicReference<Transaction>();
        doAnswer(call -> {
                    seen.set(call.getArgument(0));
                    return record("prepareSettlement");
                })
                .when(economy)
                .prepareSettlement(any());
        var _ = transactions.submit(buy());
        worker();
        tick(); // goods moved, the money stage is queued
        seen.get().setSettlementTxnId(4242L); // the ledger reported the transfer, then the plugin was disabled

        assertThat(transactions.shutdown(50)).isFalse();

        verify(recovery)
                .recordInFlight(
                        eq(seen.get().getTradeId()),
                        eq(TradeRecoveryService.MONEY_IN_FLIGHT),
                        eq(true),
                        eq(false),
                        any(PendingTransaction.class),
                        eq(4242L));
    }

    // ── shutdown that times out leaves recovery evidence ───────────────────────────────────────

    private void recorded(String state, boolean goodsMoved, boolean moneySettled) {
        var pending = org.mockito.ArgumentCaptor.forClass(PendingTransaction.class);
        verify(recovery)
                .recordInFlight(any(UUID.class), eq(state), eq(goodsMoved), eq(moneySettled), pending.capture(), any());
        assertThat(pending.getValue().getClient()).isEqualTo(buyer);
    }

    @Test
    void aTradeStuckInTheLedgerCheckIsRecordedAsHavingMovedNothing() {
        var _ = transactions.submit(buy()); // its worker stage never runs

        assertThat(transactions.shutdown(50)).isFalse();

        recorded(TradeRecoveryService.ECONOMY_CHECK, false, false);
        verify(recovery, never()).record(any(), any());
    }

    @Test
    void aTradeWhoseMoneyIsStillInFlightIsRecordedWithTheLedgerDedupKeyOfItsSettlement() {
        var settledTrade = org.mockito.ArgumentCaptor.forClass(Transaction.class);
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick(); // the goods have moved; the money stage is queued but never runs

        assertThat(transactions.shutdown(50)).isFalse();

        assertThat(result).isNotDone();
        assertThat(count(buyer.getInventory(), can)).isEqualTo(2);
        var tradeId = org.mockito.ArgumentCaptor.forClass(UUID.class);
        verify(recovery)
                .recordInFlight(
                        tradeId.capture(),
                        eq(TradeRecoveryService.MONEY_IN_FLIGHT),
                        eq(true),
                        eq(false),
                        any(PendingTransaction.class),
                        org.mockito.ArgumentMatchers.isNull());
        // The recorded id is the one the ledger leg would have been keyed by (chestshop:settle:<id>):
        // finish the money stage the way a late worker would and compare.
        worker();
        verify(economy).settle(any(), any(), any(), settledTrade.capture());
        assertThat(settledTrade.getValue().getTradeId()).isEqualTo(tradeId.getValue());
    }

    @Test
    void everyTradeStillInFlightIsRecordedAndFinishedOnesAreNot() {
        Player other = server.addPlayer("Other");
        var otherBlock = sign.getWorld().getBlockAt(0, 64, 2);
        otherBlock.setType(Material.OAK_SIGN);
        var otherSign = (Sign) otherBlock.getState();
        otherSign.setLine(0, "Seller");
        otherSign.setLine(1, "2");
        otherSign.setLine(2, "B 10:S 6");
        otherSign.setLine(3, "carlton_dry*");
        otherSign.update();
        other.teleport(otherSign.getLocation().clone());

        CompletableFuture<Boolean> done = transactions.submit(buy());
        worker();
        tick();
        worker();
        tick();
        assertThat(done).isCompletedWithValue(true);
        var _ = transactions.submit(buy(other, otherSign)); // stuck in its ledger check
        var _ = transactions.submit(buy()); // the first player trades again and also gets stuck

        assertThat(transactions.shutdown(50)).isFalse();

        var states = org.mockito.ArgumentCaptor.forClass(String.class);
        var ids = org.mockito.ArgumentCaptor.forClass(UUID.class);
        verify(recovery, org.mockito.Mockito.times(2))
                .recordInFlight(ids.capture(), states.capture(), anyBoolean(), anyBoolean(), any(), any());
        assertThat(states.getAllValues()).containsOnly(TradeRecoveryService.ECONOMY_CHECK);
        assertThat(ids.getAllValues()).doesNotHaveDuplicates();
    }

    @Test
    void aShutdownThatDrainsInTimeRecordsNothing() {
        scheduler = ManualTradeScheduler.withWorker();
        transactions = rewire(scheduler);
        var _ = transactions.submit(buy());
        scheduler.disableMain();

        assertThat(transactions.shutdown(10_000)).isTrue();

        verify(recovery, never()).recordInFlight(any(), anyString(), anyBoolean(), anyBoolean(), any(), any());
    }

    // ── staged validation (the purchase preview) ───────────────────────────────────────────────

    @Test
    void aValidationReadsTheLedgerOnAWorkerAndAnswersOnTheMainThread() {
        CompletableFuture<Boolean> result = transactions.validateStaged(buy());

        assertThat(calls).isEmpty(); // stage 1 looked at the world only
        assertThat(result).isNotDone();
        worker();
        assertThat(calls).containsExactly("hasAccount@async", "hasFunds@async");
        assertThat(result).isNotDone();
        tick();

        assertThat(result).isCompletedWithValue(true);
        assertThat(calls).noneMatch(call -> call.startsWith("settle"));
        assertThat(count(buyer.getInventory(), can)).isZero(); // nothing moved
        assertThat(count(chest, can)).isEqualTo(5);
    }

    @Test
    void aValidationThatFailsTheWorldChecksAnswersAtOnceAndTellsThePlayer() {
        chest.clear();

        CompletableFuture<Boolean> result = transactions.validateStaged(buy());

        assertThat(result).isCompletedWithValue(false);
        assertThat(scheduler.pendingAsync()).isZero();
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.NOT_ENOUGH_STOCK"));
    }

    @Test
    void aValidationThatCannotAffordItIsToldAfterTheLedgerCheck() {
        when(economy.hasFunds(any(), any())).thenAnswer(call -> {
            record("hasFunds");
            return false;
        });
        when(economy.getBalance(any())).thenReturn(BigDecimal.ZERO);

        CompletableFuture<Boolean> result = transactions.validateStaged(buy());
        worker();
        verify(message, never()).send(any(CommandSender.class), anyString());
        tick();

        assertThat(result).isCompletedWithValue(false);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.NOT_ENOUGH_MONEY"));
    }

    @Test
    void aValidationWhoseLedgerCannotBeReachedRejectsInsteadOfGuessing() {
        when(economy.hasFunds(any(), any())).thenThrow(new IllegalStateException("db down"));

        CompletableFuture<Boolean> result = transactions.validateStaged(buy());
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
    }

    @Test
    void aValidationForAPlayerWhoLeftWhileTheLedgerWasReadShowsNobodyAnything() {
        CompletableFuture<Boolean> result = transactions.validateStaged(buy());
        worker();
        buyer.disconnect();
        tick();

        assertThat(result).isCompletedWithValue(false);
        verify(message, never()).send(any(CommandSender.class), anyString());
    }

    @Test
    void aPlayerHasOneValidationInFlightAndItDoesNotHoldTheShop() {
        Player other = server.addPlayer("Other");
        other.teleport(sign.getLocation().clone());
        CompletableFuture<Boolean> first = transactions.validateStaged(buy());

        // The same player again: dropped silently.
        assertThat(transactions.validateStaged(buy())).isCompletedWithValue(false);
        verify(message, never()).send(any(CommandSender.class), anyString());
        // Someone else can still look at, and trade at, the same shop.
        CompletableFuture<Boolean> theirs = transactions.validateStaged(buy(other, sign));
        assertThat(theirs).isNotDone();
        assertThat(scheduler.pendingAsync()).isEqualTo(2);

        worker();
        worker();
        tick();
        tick();
        assertThat(first).isCompletedWithValue(true);
        assertThat(theirs).isCompletedWithValue(true);
        // Released: the first player can trade now.
        assertThat(transactions.submit(buy())).isNotDone();
    }

    @Test
    void aValidationInFlightHoldsShutdownUntilItFinishesAndNothingIsRecordedForIt() {
        scheduler = ManualTradeScheduler.withWorker();
        transactions = rewire(scheduler);
        CompletableFuture<Boolean> result = transactions.validateStaged(buy());
        scheduler.disableMain();

        assertThat(transactions.shutdown(10_000)).isTrue();

        assertThat(result).isCompletedWithValue(true);
        verify(recovery, never()).recordInFlight(any(), anyString(), anyBoolean(), anyBoolean(), any(), any());
    }

    @Test
    void aValidationThatCannotFinishInTimeIsAbandonedWithoutRecoveryEvidence() {
        CompletableFuture<Boolean> stuck = transactions.validateStaged(buy());

        assertThat(transactions.shutdown(50)).isFalse();

        assertThat(stuck).isNotDone();
        verify(recovery, never()).recordInFlight(any(), anyString(), anyBoolean(), anyBoolean(), any(), any());
    }

    @Test
    void aValidationAfterShutdownIsRefused() {
        transactions.shutdown(10);

        CompletableFuture<Boolean> result = transactions.validateStaged(buy());

        assertThat(result).isCompletedWithValue(false);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
        assertThat(calls).isEmpty();
    }
}
