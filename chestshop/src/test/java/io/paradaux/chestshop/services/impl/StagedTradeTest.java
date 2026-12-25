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
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.SETTLED;
        });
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
        goods = new GoodsTransferImpl(inventory, config, recovery, shops);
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

        // Stage 3 (main): the goods leave the shop and are held; the money has not moved and the buyer has
        // not received anything yet.
        tick();
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(3);
        assertThat(calls).doesNotContain("settle@async").doesNotContain("settle@main");
        assertThat(calls).contains("prepareSettlement@main", "captureSale@main");

        // Stage 4 (async): the money settles and the sale is recorded.
        worker();
        assertThat(calls).contains("settle@async", "recordSale@async");
        assertThat(result).isNotDone();

        // Stage 5 (main): the money settled, so the held goods are delivered; then the reactions.
        tick();
        assertThat(result).isCompletedWithValue(true);
        assertThat(count(buyer.getInventory(), can)).isEqualTo(2);
        assertThat(count(chest, can)).isEqualTo(3);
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
        // The seller's items are held, in neither inventory, until the money settles.
        assertThat(count(buyer.getInventory(), can)).isEqualTo(3);
        assertThat(count(chest, can)).isEqualTo(5);
        worker();
        tick();
        assertThat(count(chest, can)).isEqualTo(7);

        assertThat(result).isCompletedWithValue(true);
        assertThat(calls).contains("hasFunds@async", "settle@async", "recordSale@async");
        assertThat(calls).noneMatch(call -> call.endsWith("@main") && call.startsWith("has"));
        assertThat(calls).noneMatch(call -> call.startsWith("settle") && call.endsWith("@main"));
    }

    @Test
    void aSettledTradeRunsItsPostTradeReactionsInRegistrationOrder() {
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
    void aFailingStockCounterDoesNotHideTheSettledTradeFromTheRestOfTheReactions() {
        org.mockito.Mockito.doThrow(new IllegalStateException("counter"))
                .when(stockCounter)
                .onTransaction(any());
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        verifyEveryLaterReactionRan();
    }

    @Test
    void aFailingPurchaseObserverDoesNotHideTheSettledTradeFromTheRestOfTheReactions() {
        org.mockito.Mockito.doThrow(new IllegalStateException("observer"))
                .when(purchases)
                .publish(any());
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        verifyEveryLaterReactionRan();
    }

    private void verifyEveryLaterReactionRan() {
        verify(postTrade).deleteEmptyShop(any(Transaction.class));
        verify(economy).migrateLegacyBusinessSign(any(Transaction.class));
        verify(market).publishShop(any());
        verify(postTrade).logTransaction(any(Transaction.class));
        verify(postTrade).sendTransactionMessages(any(Transaction.class));
        verify(metrics).onTransaction(any(Transaction.class));
    }

    @Test
    void aSettledPurchaseIsPublishedBeforeALogStepThatFailsAndTheTradeStillCompletes() {
        org.mockito.Mockito.doThrow(new IllegalStateException("log unavailable"))
                .when(postTrade)
                .logTransaction(any());
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        var order = org.mockito.Mockito.inOrder(purchases, postTrade);
        order.verify(purchases).publish(any(Transaction.class));
        order.verify(postTrade).deleteEmptyShop(any(Transaction.class));
        order.verify(postTrade).logTransaction(any(Transaction.class));
    }

    @Test
    void aSettledPurchaseIsPublishedBeforeAMessageStepThatFailsAndTheTradeStillCompletes() {
        org.mockito.Mockito.doThrow(new IllegalStateException("message unavailable"))
                .when(postTrade)
                .sendTransactionMessages(any());
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        var order = org.mockito.Mockito.inOrder(purchases, postTrade);
        order.verify(purchases).publish(any(Transaction.class));
        order.verify(postTrade).deleteEmptyShop(any(Transaction.class));
        order.verify(postTrade).sendTransactionMessages(any(Transaction.class));
    }

    // ── failures ───────────────────────────────────────────────────────────────────────────────

    @Test
    void aRefusedMoneyLegPutsTheGoodsBackOnTheMainThread() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.REFUSED;
        });
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(3); // held
        worker();
        assertThat(result).isNotDone();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(5);
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
        assertThat(calls).doesNotContain("recordSale@async");
        verify(postTrade, never()).sendTransactionMessages(any());
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
        // A cancelled trade only refreshes the stock counter; no settled-trade reaction runs.
        verify(stockCounter).onTransaction(any(Transaction.class));
        verify(purchases, never()).publish(any());
        verify(postTrade, never()).deleteEmptyShop(any());
        verify(economy, never()).migrateLegacyBusinessSign(any());
        verify(market, never()).publishShop(any());
        verify(postTrade, never()).logTransaction(any());
        verify(metrics, never()).onTransaction(any());
    }

    @Test
    void goodsThatCannotGoBackToAFullShopAreRecordedForStaffNotDropped() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.REFUSED;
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
        var owed = org.mockito.ArgumentCaptor.forClass(ItemStack[].class);
        verify(recovery)
                .recordOutstanding(
                        any(Transaction.class),
                        eq(TradeRecoveryService.REASON_NOT_RETURNED),
                        eq(EconomyService.SettleResult.REFUSED),
                        eq(TradeRecoveryService.Owed.SHOP_OWNER),
                        owed.capture(),
                        org.mockito.ArgumentMatchers.isNull());
        assertThat(owed.getValue()).hasSize(1);
        assertThat(owed.getValue()[0].getAmount()).isEqualTo(2);
        assertThat(count(buyer.getInventory(), can)).isZero();
    }

    // ── the ledger's answer decides who gets the goods (ADT-232) ───────────────────────────────

    @Test
    void aRefusedPurchaseLeavesTheShopWholeEvenIfTheBuyerEmptiesTheirInventoryMeanwhile() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.REFUSED;
        });
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick(); // the goods are taken from the shop and held
        buyer.getInventory().clear(); // whatever the buyer does now cannot change who gets the goods
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(chest, can)).isEqualTo(5);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(calls).doesNotContain("recordSale@async");
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aRefusedSaleGivesTheSellerEveryItemBack() {
        buyer.getInventory().addItem(can.clone());
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.REFUSED;
        });
        CompletableFuture<Boolean> result = transactions.submit(sell());
        worker();
        tick();
        assertThat(count(buyer.getInventory(), can)).isEqualTo(3);
        assertThat(count(chest, can)).isEqualTo(5); // the shop has not been given them either
        chest.clear(); // the shop's owner empties the container while the payment is in flight
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isEqualTo(5);
        assertThat(count(chest, can)).isZero();
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aSettledPurchaseDeliversWhatFitsAndDropsTheRestAtABuyerWhoseInventoryFilledUp() {
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        // While the money was in flight the buyer's inventory filled up, leaving room for one item.
        // MockBukkit's addItem also fills the armour and off-hand slots, so every slot is occupied.
        for (int slot = 1; slot < buyer.getInventory().getSize(); slot++) {
            buyer.getInventory().setItem(slot, new ItemStack(Material.STONE, 64));
        }
        ItemStack nearlyFull = can.clone();
        nearlyFull.setAmount(63);
        buyer.getInventory().setItem(0, nearlyFull);
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        assertThat(count(buyer.getInventory(), can)).isEqualTo(64);
        int onTheGround = buyer.getWorld().getEntitiesByClass(org.bukkit.entity.Item.class).stream()
                .mapToInt(dropped -> dropped.getItemStack().getAmount())
                .sum();
        assertThat(onTheGround).isEqualTo(1);
        assertThat(count(chest, can)).isEqualTo(3);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_GOODS_DROPPED"));
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aSettledPurchaseForABuyerWhoLeftIsRecordedForThemNotLost() {
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        buyer.disconnect();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        var owed = org.mockito.ArgumentCaptor.forClass(ItemStack[].class);
        verify(recovery)
                .recordOutstanding(
                        any(Transaction.class),
                        eq(TradeRecoveryService.REASON_NOT_DELIVERED),
                        eq(EconomyService.SettleResult.SETTLED),
                        eq(TradeRecoveryService.Owed.CLIENT),
                        owed.capture(),
                        org.mockito.ArgumentMatchers.isNull());
        assertThat(owed.getValue()).hasSize(1);
        assertThat(owed.getValue()[0].isSimilar(can)).isTrue();
        assertThat(owed.getValue()[0].getAmount()).isEqualTo(2);
        assertThat(count(chest, can)).isEqualTo(3);
        assertThat(calls).contains("publishShop@main");
    }

    @Test
    void aSettledPurchaseForABuyerWhoDiedMeanwhileIsRecordedForThemNotLost() {
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        buyer.setHealth(0);
        assertThat(buyer.isDead()).isTrue();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        var owed = org.mockito.ArgumentCaptor.forClass(ItemStack[].class);
        verify(recovery)
                .recordOutstanding(
                        any(Transaction.class),
                        eq(TradeRecoveryService.REASON_NOT_DELIVERED),
                        eq(EconomyService.SettleResult.SETTLED),
                        eq(TradeRecoveryService.Owed.CLIENT),
                        owed.capture(),
                        org.mockito.ArgumentMatchers.isNull());
        assertThat(owed.getValue()).hasSize(1);
        assertThat(owed.getValue()[0].isSimilar(can)).isTrue();
        assertThat(owed.getValue()[0].getAmount()).isEqualTo(2);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(3);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_GOODS_RECORDED"));
    }

    @Test
    void aTradeWhoseClientDiedWhileTheLedgerWasReadMovesNothingAndTellsThem() {
        CompletableFuture<Boolean> result = transactions.submit(buy());
        buyer.setHealth(0);
        assertThat(buyer.isDead()).isTrue();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(chest, can)).isEqualTo(5);
        assertThat(calls).noneMatch(call -> call.startsWith("settle"));
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aSettledSaleIntoAShopThatFilledUpRecordsTheRemainderForTheShopOwner() {
        buyer.getInventory().addItem(can.clone());
        CompletableFuture<Boolean> result = transactions.submit(sell());
        worker();
        tick();
        // While the money was in flight the shop's container filled up.
        chest.clear();
        chest.addItem(new ItemStack(Material.DIAMOND, 64 * 27));
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        var owed = org.mockito.ArgumentCaptor.forClass(ItemStack[].class);
        verify(recovery)
                .recordOutstanding(
                        any(Transaction.class),
                        eq(TradeRecoveryService.REASON_NOT_DELIVERED),
                        eq(EconomyService.SettleResult.SETTLED),
                        eq(TradeRecoveryService.Owed.SHOP_OWNER),
                        owed.capture(),
                        org.mockito.ArgumentMatchers.isNull());
        assertThat(owed.getValue()[0].getAmount()).isEqualTo(2);
        assertThat(count(buyer.getInventory(), can)).isEqualTo(3);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_GOODS_RECORDED"));
    }

    // ── an outcome the ledger did not report (ADT-261) ─────────────────────────────────────────

    @Test
    void aSettlementWithAnUnknownOutcomeKeepsTheGoodsOutOfBothInventoriesAndRecordsThem() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.UNKNOWN;
        });
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        worker();
        assertThat(calls).doesNotContain("recordSale@async");
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(3);
        var held = org.mockito.ArgumentCaptor.forClass(ItemStack[].class);
        verify(recovery)
                .recordOutstanding(
                        any(Transaction.class),
                        eq(TradeRecoveryService.REASON_SETTLEMENT_UNKNOWN),
                        eq(EconomyService.SettleResult.UNKNOWN),
                        eq(TradeRecoveryService.Owed.UNDECIDED),
                        held.capture(),
                        org.mockito.ArgumentMatchers.isNull());
        assertThat(held.getValue()[0].getAmount()).isEqualTo(2);
        verify(message).send(eq((CommandSender) buyer), eq("chestshop.TRADE_UNDER_REVIEW"));
        verify(message, never()).send(eq((CommandSender) buyer), eq("chestshop.TRADE_FAILED"));
        verify(postTrade, never()).sendTransactionMessages(any());
        verify(purchases, never()).publish(any());
    }

    @Test
    void anUnknownOutcomeForAPlayerWhoLeftStillRecordsTheGoodsAndSaysNothingToThem() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.UNKNOWN;
        });
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        buyer.disconnect();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        verify(recovery)
                .recordOutstanding(
                        any(Transaction.class),
                        eq(TradeRecoveryService.REASON_SETTLEMENT_UNKNOWN),
                        eq(EconomyService.SettleResult.UNKNOWN),
                        eq(TradeRecoveryService.Owed.UNDECIDED),
                        any(),
                        any());
        verify(message, never()).send(eq((CommandSender) buyer), eq("chestshop.TRADE_UNDER_REVIEW"));
    }

    @Test
    void aSettlementThatIsRefusedIsAskedOnceAndNotRetriedByTheTradePipeline() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.REFUSED;
        });
        var _ = transactions.submit(buy());
        worker();
        tick();
        worker();
        tick();

        assertThat(calls.stream().filter(c -> c.equals("settle@async")).count()).isEqualTo(1);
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
        org.mockito.Mockito.doReturn(null).when(settlement).takeGoods(any());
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
    void aMoneyStageThatThrowsLeavesTheOutcomeUnknownSoTheGoodsAreHeldNotReversed() {
        when(economy.settle(any(), any(), any(), any())).thenThrow(new IllegalStateException("db down"));
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(3);
        verify(recovery)
                .recordOutstanding(
                        any(Transaction.class),
                        eq(TradeRecoveryService.REASON_SETTLEMENT_UNKNOWN),
                        eq(EconomyService.SettleResult.UNKNOWN),
                        eq(TradeRecoveryService.Owed.UNDECIDED),
                        any(),
                        any());
        verify(purchases, never()).publish(any());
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
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aBuyerWhoQuitsWhileARefusedPaymentIsInFlightStillHasTheGoodsReturnedToTheShop() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.REFUSED;
        });
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick();
        buyer.disconnect(); // their saved inventory never held the goods
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(chest, can)).isEqualTo(5);
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aSellerWhoQuitsWhileARefusedPaymentIsInFlightIsOwedTheirItemsInTheRecoveryLog() {
        buyer.getInventory().addItem(can.clone());
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.REFUSED;
        });
        CompletableFuture<Boolean> result = transactions.submit(sell());
        worker();
        tick();
        buyer.disconnect();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(chest, can)).isEqualTo(5);
        verify(recovery)
                .recordOutstanding(
                        any(Transaction.class),
                        eq(TradeRecoveryService.REASON_NOT_RETURNED),
                        eq(EconomyService.SettleResult.REFUSED),
                        eq(TradeRecoveryService.Owed.CLIENT),
                        any(),
                        org.mockito.ArgumentMatchers.isNull());
    }

    // ── a player who left and came back ─────────────────────────────────────────

    /** The buyer leaves and comes back: the server then has another Player for them, holding another inventory. */
    private org.mockbukkit.mockbukkit.entity.PlayerMock rejoin() {
        buyer.disconnect();
        var again = new org.mockbukkit.mockbukkit.entity.PlayerMock(server, buyer.getName(), buyer.getUniqueId());
        server.addPlayer(again);
        again.teleport(sign.getLocation().clone());
        return again;
    }

    @Test
    void aSettledPurchaseForABuyerWhoCameBackGoesIntoTheInventoryTheyHoldNow() {
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick(); // the goods are held
        var again = rejoin();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(true);
        assertThat(count(again.getInventory(), can)).isEqualTo(2);
        assertThat(count(buyer.getInventory(), can)).isZero(); // the inventory of the session that ended
        assertThat(count(chest, can)).isEqualTo(3);
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aRefusedSaleForASellerWhoCameBackReturnsTheItemsToTheInventoryTheyHoldNow() {
        buyer.getInventory().addItem(can.clone());
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.REFUSED;
        });
        CompletableFuture<Boolean> result = transactions.submit(sell());
        worker();
        tick(); // two of the five cans are held
        var again = rejoin();
        worker();
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(again.getInventory(), can)).isEqualTo(2);
        assertThat(count(buyer.getInventory(), can)).isEqualTo(3); // as the goods stage left it
        assertThat(count(chest, can)).isEqualTo(5);
        verify(message).send(eq((CommandSender) again), eq("chestshop.TRADE_FAILED"));
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aSellerWhoCameBackBeforeTheGoodsMovedIsNotTradedWith() {
        buyer.getInventory().addItem(can.clone());
        CompletableFuture<Boolean> result = transactions.submit(sell());
        worker(); // the ledger has been read; the goods stage is queued
        var again = rejoin();
        again.getInventory().addItem(can.clone()); // what they hold now
        tick();

        assertThat(result).isCompletedWithValue(false);
        assertThat(count(buyer.getInventory(), can)).isEqualTo(5);
        assertThat(count(again.getInventory(), can)).isEqualTo(5);
        assertThat(count(chest, can)).isEqualTo(5);
        assertThat(scheduler.pendingAsync()).isZero(); // no money stage
        verify(economy, never()).settle(any(), any(), any(), any());
        verify(message, never()).send(any(CommandSender.class), anyString());
    }

    @Test
    void aQueuedTradeOfAPlayerWhoCameBackEndsBeforeItsLedgerCheck() {
        CompletableFuture<Boolean> first = transactions.submit(buy());
        CompletableFuture<Boolean> second = transactions.submit(buy()); // waits for the first
        worker(); // the first trade's ledger check
        rejoin(); // no cancelQueuedTrades: the quit event was missed
        tick(); // the first trade ends at its goods stage, and the second gets its turn

        assertThat(first).isCompletedWithValue(false);
        assertThat(second).isCompletedWithValue(false);
        assertThat(scheduler.pendingAsync()).isZero(); // the second never reached its ledger check
        assertThat(calls.stream().filter("hasFunds@async"::equals)).hasSize(1);
        assertThat(count(chest, can)).isEqualTo(5);
        verify(economy, never()).settle(any(), any(), any(), any());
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
            return EconomyService.SettleResult.REFUSED;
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
                .takeGoods(any());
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
        verify(settlement, never()).returnGoods(any(), any());
        assertThat(count(chest, can)).isEqualTo(5);
        assertThat(calls).noneMatch(call -> call.startsWith("settle"));
    }

    @Test
    void aPlayerWhoQuitDuringTheMoneyStageIsNotToldTheTradeFailed() {
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            record("settle");
            return EconomyService.SettleResult.REFUSED;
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

            when(economy.settle(any(), any(), any(), any())).thenReturn(EconomyService.SettleResult.REFUSED);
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
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aTradeWhoseMoneyLegHadNotStartedGetsItsGoodsBackAndItsMoneyNeverMoves() {
        var prepared = new java.util.concurrent.atomic.AtomicReference<Transaction>();
        doAnswer(call -> {
                    prepared.set(call.getArgument(0));
                    return record("prepareSettlement");
                })
                .when(economy)
                .prepareSettlement(any());
        CompletableFuture<Boolean> result = transactions.submit(buy());
        worker();
        tick(); // the goods are held; the money stage is queued and has not run

        assertThat(transactions.shutdown(50)).isFalse();

        assertThat(result).isNotDone();
        // The ledger was never asked, so the goods the trade held went back to where they came from.
        assertThat(count(buyer.getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(5);
        // The row names the trade by the id its ledger leg is keyed by (chestshop:settle:<id>).
        verify(recovery)
                .recordInFlight(
                        eq(prepared.get().getTradeId()),
                        eq(TradeRecoveryService.MONEY_IN_FLIGHT),
                        eq(true),
                        eq(false),
                        any(PendingTransaction.class),
                        org.mockito.ArgumentMatchers.isNull(),
                        eq(TransactionServiceImpl.RETURNED_TO_SOURCE));

        // A worker that reaches the money stage after the shutdown gave up does not send it.
        worker();
        verify(economy, never()).settle(any(), any(), any(), any());
        assertThat(count(chest, can)).isEqualTo(5);
        assertThat(count(buyer.getInventory(), can)).isZero();
    }

    @Test
    void aTradeWhoseMoneyIsBeingSettledWhenTheShutdownGivesUpKeepsItsGoodsForStaff() throws Exception {
        scheduler = ManualTradeScheduler.withWorker();
        transactions = rewire(scheduler);
        var asked = new java.util.concurrent.CountDownLatch(1);
        var answer = new java.util.concurrent.CountDownLatch(1);
        var answered = new java.util.concurrent.CountDownLatch(1);
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            asked.countDown();
            assertThat(answer.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return EconomyService.SettleResult.SETTLED;
        });
        doAnswer(call -> {
                    answered.countDown();
                    return null;
                })
                .when(market)
                .recordSale(any(), any());
        var _ = transactions.submit(buy());
        awaitMainStage();
        tick(); // the goods are held, and a worker starts the money stage
        assertThat(asked.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        assertThat(transactions.shutdown(50)).isFalse();

        // The ledger has been asked and has not answered: the money may still move, so neither side gets the goods.
        assertThat(count(chest, can)).isEqualTo(3);
        assertThat(count(buyer.getInventory(), can)).isZero();
        var owed = org.mockito.ArgumentCaptor.forClass(ItemStack[].class);
        verify(recovery)
                .recordOutstanding(
                        any(Transaction.class),
                        eq(TradeRecoveryService.REASON_SETTLEMENT_UNKNOWN),
                        eq(EconomyService.SettleResult.UNKNOWN),
                        eq(TradeRecoveryService.Owed.UNDECIDED),
                        owed.capture(),
                        org.mockito.ArgumentMatchers.isNull());
        assertThat(owed.getValue()).hasSize(1);
        assertThat(owed.getValue()[0].isSimilar(can)).isTrue();
        assertThat(owed.getValue()[0].getAmount()).isEqualTo(2);
        verify(recovery)
                .recordInFlight(
                        any(UUID.class),
                        eq(TradeRecoveryService.MONEY_IN_FLIGHT),
                        eq(true),
                        eq(false),
                        any(PendingTransaction.class),
                        org.mockito.ArgumentMatchers.isNull(),
                        eq(TransactionServiceImpl.HELD_FOR_REVIEW));

        // The ledger's answer arrives after the shutdown gave up: it moves no goods.
        answer.countDown();
        assertThat(answered.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(count(chest, can)).isEqualTo(3);
        assertThat(count(buyer.getInventory(), can)).isZero();
    }

    /** Wait for a real worker to hand a stage to the main thread. */
    private void awaitMainStage() {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (scheduler.pendingMain() == 0) {
            assertThat(System.nanoTime())
                    .as("a worker handed a stage to the main thread in time")
                    .isLessThan(deadline);
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }

    /** The two players of {@link #shutdownWithOneMoneyLegLate}: whose money leg reached the ledger, and whose did not. */
    private record LateLeg(Player asked, Player abandoned) {}

    /**
     * Two trades at two signs hold their goods, with their money stages queued, when the drain gives
     * up. The first one the shutdown reaches loses its money leg. While that trade is being recorded,
     * the worker runs what is queued, as a worker that was a moment late would: the other trade's money
     * leg reaches the ledger, which answers {@code ledgerAnswer}, before the shutdown reaches it.
     */
    private LateLeg shutdownWithOneMoneyLegLate(EconomyService.SettleResult ledgerAnswer) {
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
        var asked = new java.util.concurrent.atomic.AtomicReference<Player>();
        when(economy.settle(any(), any(), any(), any())).thenAnswer(call -> {
            asked.set(call.getArgument(1));
            if (ledgerAnswer == EconomyService.SettleResult.SETTLED) {
                call.getArgument(3, Transaction.class).setSettlementTxnId(4242L);
            }
            return ledgerAnswer;
        });
        doAnswer(call -> {
                    while (scheduler.runAsync()) {
                        // the late worker
                    }
                    return null;
                })
                .when(recovery)
                .recordInFlight(any(), anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
        var _ = transactions.submit(buy());
        var _ = transactions.submit(buy(other, otherSign));
        worker();
        worker();
        tick();
        tick(); // each trade holds two cans; both money stages are queued
        assertThat(count(chest, can)).isEqualTo(1);

        assertThat(transactions.shutdown(50)).isFalse();

        verify(economy, org.mockito.Mockito.times(1)).settle(any(), any(), any(), any());
        Player abandoned = asked.get().equals(buyer) ? other : buyer;
        // The trade whose money leg never started has its goods back in the shop.
        verify(recovery)
                .recordInFlight(
                        any(UUID.class),
                        eq(TradeRecoveryService.MONEY_IN_FLIGHT),
                        eq(true),
                        eq(false),
                        tradeOf(abandoned),
                        org.mockito.ArgumentMatchers.isNull(),
                        eq(TransactionServiceImpl.RETURNED_TO_SOURCE));
        assertThat(count(abandoned.getInventory(), can)).isZero();
        return new LateLeg(asked.get(), abandoned);
    }

    private static PendingTransaction tradeOf(Player client) {
        return org.mockito.ArgumentMatchers.argThat(
                pending -> pending != null && pending.getClient().equals(client));
    }

    @Test
    void aTradeTheLedgerSettledAsTheShutdownGaveUpHasItsGoodsDelivered() {
        LateLeg late = shutdownWithOneMoneyLegLate(EconomyService.SettleResult.SETTLED);

        assertThat(count(late.asked().getInventory(), can)).isEqualTo(2);
        assertThat(count(chest, can)).isEqualTo(3);
        verify(recovery)
                .recordInFlight(
                        any(UUID.class),
                        eq(TradeRecoveryService.REACTIONS_PENDING),
                        eq(true),
                        eq(true),
                        tradeOf(late.asked()),
                        eq(4242L),
                        eq(TransactionServiceImpl.DELIVERED));
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aTradeTheLedgerRefusedAsTheShutdownGaveUpHasItsGoodsReturned() {
        LateLeg late = shutdownWithOneMoneyLegLate(EconomyService.SettleResult.REFUSED);

        assertThat(count(late.asked().getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(5);
        verify(recovery)
                .recordInFlight(
                        any(UUID.class),
                        eq(TradeRecoveryService.REACTIONS_PENDING),
                        eq(true),
                        eq(false),
                        tradeOf(late.asked()),
                        org.mockito.ArgumentMatchers.isNull(),
                        eq(TransactionServiceImpl.RETURNED_TO_SOURCE));
        verify(recovery, never()).recordOutstanding(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aTradeWhoseLedgerAnswerIsUnknownAsTheShutdownGaveUpKeepsItsGoodsForStaff() {
        LateLeg late = shutdownWithOneMoneyLegLate(EconomyService.SettleResult.UNKNOWN);

        assertThat(count(late.asked().getInventory(), can)).isZero();
        assertThat(count(chest, can)).isEqualTo(3); // only the other trade's goods are back
        verify(recovery)
                .recordInFlight(
                        any(UUID.class),
                        eq(TradeRecoveryService.REACTIONS_PENDING),
                        eq(true),
                        eq(false),
                        tradeOf(late.asked()),
                        org.mockito.ArgumentMatchers.isNull(),
                        eq(TransactionServiceImpl.HELD_FOR_REVIEW));
        var owed = org.mockito.ArgumentCaptor.forClass(ItemStack[].class);
        verify(recovery)
                .recordOutstanding(
                        any(Transaction.class),
                        eq(TradeRecoveryService.REASON_SETTLEMENT_UNKNOWN),
                        eq(EconomyService.SettleResult.UNKNOWN),
                        eq(TradeRecoveryService.Owed.UNDECIDED),
                        owed.capture(),
                        org.mockito.ArgumentMatchers.isNull());
        assertThat(owed.getValue()).hasSize(1);
        assertThat(owed.getValue()[0].getAmount()).isEqualTo(2);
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
