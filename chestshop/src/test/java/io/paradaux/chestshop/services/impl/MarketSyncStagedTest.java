package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.MarketSyncService;
import io.paradaux.chestshop.services.PreviewService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.ShopStockPublisher;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.treasury.api.MarketApi;
import io.paradaux.treasury.api.market.ChestShopSaleRecord;
import io.paradaux.treasury.api.market.ChestShopShopRecord;
import java.math.BigDecimal;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The market's share of a staged trade: classify the owner and write the sale off the main thread,
 * with everything that reads Bukkit assembled beforehand on it.
 */
class MarketSyncStagedTest {

    private MarketService marketService;
    private SignService signService;
    private ShopStockPublisher stockPublisher;
    private PreviewService previews;
    private MarketApi market;
    private MarketSyncServiceImpl sync;

    private final MarketService.Owner owner = new MarketService.Owner(7, "BUSINESS", 3, null, false);

    @BeforeEach
    void wire() {
        marketService = mock(MarketService.class);
        signService = mock(SignService.class);
        stockPublisher = mock(ShopStockPublisher.class);
        previews = mock(PreviewService.class);
        market = mock(MarketApi.class);
        sync = new MarketSyncServiceImpl(
                mock(JavaPlugin.class),
                marketService,
                mock(ItemService.class),
                signService,
                mock(ShopBlockService.class),
                mock(AccountService.class),
                previews,
                stockPublisher);
        lenient().when(marketService.enabled()).thenReturn(true);
        lenient().when(marketService.market()).thenReturn(market);
    }

    private Sign signAt(String itemLine) {
        Sign sign = mock(Sign.class);
        when(sign.getLines()).thenReturn(new String[] {"Seller", "1", "B 5", itemLine});
        World world = mock(World.class);
        when(world.getName()).thenReturn("world");
        Location location = mock(Location.class);
        when(location.getWorld()).thenReturn(world);
        when(location.getBlockX()).thenReturn(1);
        when(location.getBlockY()).thenReturn(64);
        when(location.getBlockZ()).thenReturn(2);
        when(sign.getLocation()).thenReturn(location);
        return sign;
    }

    private Transaction trade(Sign sign, ItemStack item) {
        Transaction trade = mock(Transaction.class);
        Player client = mock(Player.class);
        when(client.getUniqueId()).thenReturn(UUID.randomUUID());
        Account ownerAccount = mock(Account.class);
        when(ownerAccount.getUuid()).thenReturn(UUID.randomUUID());
        when(trade.getStock()).thenReturn(new ItemStack[] {item});
        when(trade.getSign()).thenReturn(sign);
        when(trade.getClient()).thenReturn(client);
        when(trade.getOwnerAccount()).thenReturn(ownerAccount);
        when(trade.getOwnerInventory()).thenReturn(mock(Inventory.class));
        when(trade.getTransactionType()).thenReturn(Transaction.TransactionType.BUY);
        when(trade.getExactPrice()).thenReturn(new BigDecimal("5"));
        return trade;
    }

    private ChestShopSaleRecord sale(Long txnId, BigDecimal tax) {
        return new ChestShopSaleRecord(
                txnId,
                "BUY",
                UUID.randomUUID(),
                7,
                "BUSINESS",
                3,
                null,
                false,
                "STONE",
                "STONE",
                "Stone",
                false,
                null,
                1,
                new BigDecimal("5"),
                new BigDecimal("5"),
                tax,
                "world",
                1,
                64,
                2,
                9);
    }

    // ── resolveOwner ───────────────────────────────────────────────────────────────────────────

    @Test
    void resolveOwner_classifiesTheShopOwnerFromTheLedger() {
        Sign sign = signAt("STONE");
        PendingTransaction pending = mock(PendingTransaction.class);
        UUID ownerUuid = UUID.randomUUID();
        Account account = mock(Account.class);
        when(account.getUuid()).thenReturn(ownerUuid);
        when(pending.getOwnerAccount()).thenReturn(account);
        when(pending.getSign()).thenReturn(sign);
        when(signService.isAdminShop(sign)).thenReturn(false);
        when(marketService.ownerFromUuid(ownerUuid, false)).thenReturn(owner);

        assertThat(sync.resolveOwner(pending)).isSameAs(owner);
    }

    @Test
    void resolveOwner_marketOff_doesNotAskTheLedger() {
        when(marketService.enabled()).thenReturn(false);

        assertThat(sync.resolveOwner(mock(PendingTransaction.class))).isNull();
        verify(marketService, never()).ownerFromUuid(any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void resolveOwner_aLedgerFailureLosesTheAnalyticsNotTheTrade() {
        PendingTransaction pending = mock(PendingTransaction.class);
        Sign sign = signAt("STONE");
        when(pending.getSign()).thenReturn(sign);
        when(marketService.ownerFromUuid(any(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenThrow(new IllegalStateException("db down"));

        assertThat(sync.resolveOwner(pending)).isNull();
    }

    // ── captureSale ────────────────────────────────────────────────────────────────────────────

    @Test
    void captureSale_withoutAnOwnerCapturesNothing() {
        assertThat(sync.captureSale(mock(Transaction.class), null)).isNull();
        verifyNoInteractions(previews);
        verify(marketService, never())
                .sale(
                        any(),
                        any(),
                        org.mockito.ArgumentMatchers.anyInt(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any());
    }

    @Test
    void captureSale_buildsTheSaleAndShopRowsBeforeTheMoneySettles() {
        Sign sign = signAt("STONE");
        ItemStack item = mock(ItemStack.class);
        Transaction trade = trade(sign, item);
        ChestShopSaleRecord saleRow = sale(null, BigDecimal.ZERO);
        ChestShopShopRecord shopRow = mock(ChestShopShopRecord.class);
        when(marketService.totalAmount(any())).thenReturn(1);
        when(marketService.stockOf(eq(item), any())).thenReturn(9);
        when(marketService.capacityOf(eq(item), any())).thenReturn(20);
        when(marketService.sale(
                        eq(sign),
                        eq(item),
                        eq(1),
                        any(),
                        eq(owner),
                        eq(new BigDecimal("5")),
                        eq(BigDecimal.ZERO),
                        eq("BUY"),
                        eq(9),
                        eq(null)))
                .thenReturn(saleRow);
        when(marketService.shopFromSale(eq(sign), eq(item), eq(owner), eq(9), eq(20), eq(saleRow)))
                .thenReturn(shopRow);

        MarketSyncService.SaleCapture capture = sync.captureSale(trade, owner);

        assertThat(capture.sale()).isSameAs(saleRow);
        assertThat(capture.shop()).isSameAs(shopRow);
        assertThat(capture.stock()).isEqualTo(9);
        assertThat(capture.capacity()).isEqualTo(20);
        assertThat(capture.hiddenWildcard()).isFalse();
        // Nothing has been written yet.
        verifyNoInteractions(market);
    }

    @Test
    void captureSale_aSaleToTheShopCountsTheHeldGoodsAsDelivered() {
        Sign sign = signAt("STONE");
        ItemStack item = mock(ItemStack.class);
        Transaction trade = trade(sign, item);
        when(trade.getTransactionType()).thenReturn(Transaction.TransactionType.SELL);
        ChestShopSaleRecord saleRow = sale(null, BigDecimal.ZERO);
        ChestShopShopRecord shopRow = mock(ChestShopShopRecord.class);
        when(marketService.totalAmount(any())).thenReturn(4);
        // The container while the trade holds the four items: 9 in stock, room for 20 more.
        when(marketService.stockOf(eq(item), any())).thenReturn(9);
        when(marketService.capacityOf(eq(item), any())).thenReturn(20);
        when(marketService.sale(
                        eq(sign),
                        eq(item),
                        eq(4),
                        any(),
                        eq(owner),
                        eq(new BigDecimal("5")),
                        eq(BigDecimal.ZERO),
                        eq("SELL"),
                        eq(13),
                        eq(null)))
                .thenReturn(saleRow);
        when(marketService.shopFromSale(eq(sign), eq(item), eq(owner), eq(13), eq(16), eq(saleRow)))
                .thenReturn(shopRow);

        MarketSyncService.SaleCapture capture = sync.captureSale(trade, owner);

        assertThat(capture.sale()).isSameAs(saleRow);
        assertThat(capture.shop()).isSameAs(shopRow);
        assertThat(capture.stock()).isEqualTo(13);
        assertThat(capture.capacity()).isEqualTo(16);
    }

    @Test
    void captureSale_aSaleToTheShopNeverCapturesANegativeCapacity() {
        Sign sign = signAt("STONE");
        ItemStack item = mock(ItemStack.class);
        Transaction trade = trade(sign, item);
        when(trade.getTransactionType()).thenReturn(Transaction.TransactionType.SELL);
        ChestShopSaleRecord saleRow = sale(null, BigDecimal.ZERO);
        when(marketService.totalAmount(any())).thenReturn(4);
        when(marketService.stockOf(eq(item), any())).thenReturn(9);
        when(marketService.capacityOf(eq(item), any())).thenReturn(2);
        when(marketService.sale(
                        eq(sign),
                        eq(item),
                        eq(4),
                        any(),
                        eq(owner),
                        eq(new BigDecimal("5")),
                        eq(BigDecimal.ZERO),
                        eq("SELL"),
                        eq(13),
                        eq(null)))
                .thenReturn(saleRow);
        when(marketService.shopFromSale(eq(sign), eq(item), eq(owner), eq(13), eq(0), eq(saleRow)))
                .thenReturn(mock(ChestShopShopRecord.class));

        MarketSyncService.SaleCapture capture = sync.captureSale(trade, owner);

        assertThat(capture.stock()).isEqualTo(13);
        assertThat(capture.capacity()).isZero();
    }

    @Test
    void captureSale_aWildcardShopIsCapturedHiddenWithoutAShopRow() {
        Sign sign = signAt("carlton_dry*");
        ItemStack item = mock(ItemStack.class);
        Transaction trade = trade(sign, item);
        when(marketService.sale(
                        any(),
                        any(),
                        org.mockito.ArgumentMatchers.anyInt(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any()))
                .thenReturn(sale(null, BigDecimal.ZERO));

        MarketSyncService.SaleCapture capture = sync.captureSale(trade, owner);

        assertThat(capture.hiddenWildcard()).isTrue();
        assertThat(capture.shop()).isNull();
    }

    @Test
    void captureSale_anAnalyticsFailureNeverReachesTheTrade() {
        Sign sign = signAt("STONE");
        ItemStack item = mock(ItemStack.class);
        Transaction trade = trade(sign, item);
        when(marketService.totalAmount(any())).thenThrow(new IllegalStateException("boom"));

        assertThat(sync.captureSale(trade, owner)).isNull();
    }

    @Test
    void captureSale_marketOffCapturesNothing() {
        when(marketService.enabled()).thenReturn(false);

        assertThat(sync.captureSale(mock(Transaction.class), owner)).isNull();
    }

    @Test
    void captureSale_aTradeWithNoStockCapturesNothing() {
        Transaction none = mock(Transaction.class);
        when(none.getStock()).thenReturn(null);
        Transaction empty = mock(Transaction.class);
        when(empty.getStock()).thenReturn(new ItemStack[0]);
        Transaction blank = mock(Transaction.class);
        when(blank.getStock()).thenReturn(new ItemStack[] {null});

        assertThat(sync.captureSale(none, owner)).isNull();
        assertThat(sync.captureSale(empty, owner)).isNull();
        assertThat(sync.captureSale(blank, owner)).isNull();
    }

    @Test
    void captureSale_anAdminSellHasNoShopStockToRecord() {
        Sign sign = signAt("STONE");
        ItemStack item = mock(ItemStack.class);
        Transaction trade = trade(sign, item);
        when(trade.getTransactionType()).thenReturn(Transaction.TransactionType.SELL);
        when(signService.isAdminShop(sign)).thenReturn(true);
        when(marketService.sale(
                        any(),
                        any(),
                        org.mockito.ArgumentMatchers.anyInt(),
                        any(),
                        any(),
                        any(),
                        any(),
                        eq("SELL"),
                        eq(null),
                        eq(null)))
                .thenReturn(sale(null, BigDecimal.ZERO));

        MarketSyncService.SaleCapture capture = sync.captureSale(trade, owner);

        assertThat(capture.stock()).isNull();
        assertThat(capture.capacity()).isNull();
        verify(marketService, never()).stockOf(any(), any());
    }

    // ── recordSale ─────────────────────────────────────────────────────────────────────────────

    @Test
    void recordSale_writesTheCapturedRowWithTheLedgerTxnAndTheTaxActuallyCharged() {
        ChestShopSaleRecord prototype = sale(null, BigDecimal.ZERO);
        Transaction trade = mock(Transaction.class);
        when(trade.getSettlementTxnId()).thenReturn(1234L);
        when(trade.getSalesTax()).thenReturn(new BigDecimal("0.25"));

        sync.recordSale(new MarketSyncService.SaleCapture(prototype, null, null, 9, 20, false), trade);

        var written = org.mockito.ArgumentCaptor.forClass(ChestShopSaleRecord.class);
        verify(market).recordSale(written.capture());
        ChestShopSaleRecord row = written.getValue();
        assertThat(row.txnId()).isEqualTo(1234L);
        assertThat(row.taxAmount()).isEqualByComparingTo("0.25");
        // Everything else is what was captured on the main thread.
        assertThat(row)
                .usingRecursiveComparison()
                .ignoringFields("txnId", "taxAmount")
                .isEqualTo(prototype);
    }

    @Test
    void recordSale_aTradeWithNoLedgerTxnIsRecordedWithoutOne() {
        Transaction trade = mock(Transaction.class);
        when(trade.getSettlementTxnId()).thenReturn(null);
        when(trade.getSalesTax()).thenReturn(BigDecimal.ZERO);

        sync.recordSale(
                new MarketSyncService.SaleCapture(sale(null, BigDecimal.ZERO), null, null, 9, 20, false), trade);

        var written = org.mockito.ArgumentCaptor.forClass(ChestShopSaleRecord.class);
        verify(market).recordSale(written.capture());
        assertThat(written.getValue().txnId()).isNull();
    }

    @Test
    void recordSale_nothingCapturedWritesNothing() {
        sync.recordSale(null, mock(Transaction.class));
        verifyNoInteractions(market);
    }

    @Test
    void recordSale_aFailedWriteIsSwallowed() {
        doThrow(new IllegalStateException("db down")).when(market).recordSale(any());
        Transaction trade = mock(Transaction.class);
        when(trade.getSalesTax()).thenReturn(BigDecimal.ZERO);

        sync.recordSale(
                new MarketSyncService.SaleCapture(sale(null, BigDecimal.ZERO), null, null, 9, 20, false), trade);

        verify(market).recordSale(any());
    }

    // ── publishShop ────────────────────────────────────────────────────────────────────────────

    @Test
    void publishShop_upsertsTheShopRowAndNotesTheStock() {
        ChestShopShopRecord shop = mock(ChestShopShopRecord.class);
        Location location = signAt("STONE").getLocation();

        sync.publishShop(new MarketSyncService.SaleCapture(sale(null, BigDecimal.ZERO), shop, location, 9, 20, false));

        verify(market).upsertShop(shop);
        verify(stockPublisher).recorded(location, 9, 20);
    }

    @Test
    void publishShop_aWildcardShopIsDeactivatedNotListed() {
        Location location = signAt("carlton_dry*").getLocation();

        sync.publishShop(new MarketSyncService.SaleCapture(sale(null, BigDecimal.ZERO), null, location, 9, 20, true));

        verify(market).deactivateShop("world", 1, 64, 2);
        verify(previews).destroy("world", 1, 64, 2);
        verify(market, never()).upsertShop(any());
    }

    @Test
    void publishShop_nothingCapturedPublishesNothing() {
        sync.publishShop(null);
        verifyNoInteractions(market, stockPublisher);
    }
}
