package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.*;

import com.google.inject.Guice;
import io.paradaux.chestshop.guice.ChestShopDatabases;
import io.paradaux.chestshop.guice.DatabaseModule;
import io.paradaux.chestshop.mappers.TradeRecoveryMapper;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.support.ServerTest;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Sign;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TradeRecoveryServiceTest extends ServerTest {
    @TempDir
    Path directory;

    private Transaction trade() {
        Transaction trade = mock(Transaction.class);
        when(trade.getTradeId()).thenReturn(UUID.randomUUID());
        when(trade.getClient()).thenReturn(player("Buyer"));
        when(trade.getOwnerAccount()).thenReturn(new Account("Owner", UUID.randomUUID()));
        when(trade.getTransactionType()).thenReturn(Transaction.TransactionType.BUY);
        when(trade.getExactPrice()).thenReturn(new BigDecimal("12.50"));
        ItemStack stock = item(Material.DIAMOND, 5);
        var meta = stock.getItemMeta();
        meta.setDisplayName("Recovery gem");
        stock.setItemMeta(meta);
        when(trade.getStock()).thenReturn(new ItemStack[] {stock});
        return trade;
    }

    @Test
    void evidenceSurvivesClosingAndReopeningDatabase() throws Exception {
        var users = directory.resolve("users.db").toFile();
        var injector = Guice.createInjector(
                new DatabaseModule(users, directory.resolve("items.db").toFile()));
        Transaction trade = trade();
        Sign sign = mock(Sign.class);
        var world = server.addSimpleWorld("shops");
        when(sign.getLocation()).thenReturn(new Location(world, 10, 64, -20));
        when(trade.getSign()).thenReturn(sign);
        new TradeRecoveryService(injector.getInstance(TradeRecoveryMapper.class))
                .recordOutstanding(
                        trade,
                        TradeRecoveryService.REASON_NOT_DELIVERED,
                        EconomyService.SettleResult.SETTLED,
                        TradeRecoveryService.Owed.CLIENT,
                        trade.getStock(),
                        null);
        injector.getInstance(ChestShopDatabases.class).close();

        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + users);
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT * FROM trade_recovery")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("trade_id")).isEqualTo(trade.getTradeId().toString());
            assertThat(Instant.parse(rows.getString("recorded_at"))).isBeforeOrEqualTo(Instant.now());
            var evidence = new YamlConfiguration();
            evidence.loadFromString(rows.getString("evidence"));
            assertThat(evidence.getString("player.uuid"))
                    .isEqualTo(trade.getClient().getUniqueId().toString());
            assertThat(evidence.getString("owner.uuid"))
                    .isEqualTo(trade.getOwnerAccount().getUuid().toString());
            assertThat(evidence.getString("price")).isEqualTo("12.50");
            assertThat(evidence.getString("sign.world-uuid"))
                    .isEqualTo(world.getUID().toString());
            assertThat(evidence.getInt("sign.z")).isEqualTo(-20);
            assertThat(evidence.getList("items")).isEqualTo(java.util.Arrays.asList(trade.getStock()));
            assertThat(rows.next()).isFalse();
        }
    }

    @Test
    void evidenceRoundTripsEveryRecordedField() throws Exception {
        TradeRecoveryMapper mapper = mock(TradeRecoveryMapper.class);
        Transaction trade = trade();
        when(trade.getTransactionType()).thenReturn(Transaction.TransactionType.SELL);
        when(trade.isUnlimitedOwner()).thenReturn(true);
        when(trade.getSettlementTxnId()).thenReturn(4242L);
        Sign sign = mock(Sign.class);
        var world = server.addSimpleWorld("market");
        when(sign.getLocation()).thenReturn(new Location(world, 10, 64, -20));
        when(trade.getSign()).thenReturn(sign);

        new TradeRecoveryService(mapper)
                .recordOutstanding(
                        trade,
                        TradeRecoveryService.REASON_NOT_DELIVERED,
                        EconomyService.SettleResult.SETTLED,
                        TradeRecoveryService.Owed.CLIENT,
                        trade.getStock(),
                        new IllegalStateException("reverse failed"));

        var evidenceText = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper).insert(eq(trade.getTradeId().toString()), anyString(), evidenceText.capture());
        var evidence = new YamlConfiguration();
        evidence.loadFromString(evidenceText.getValue());
        assertThat(evidence.getInt("version")).isEqualTo(1);
        assertThat(evidence.getString("reason")).isEqualTo("GOODS_NOT_DELIVERED_AFTER_SETTLEMENT");
        assertThat(evidence.getString("player.uuid"))
                .isEqualTo(trade.getClient().getUniqueId().toString());
        assertThat(evidence.getString("player.name")).isEqualTo("Buyer");
        assertThat(evidence.getString("owner.uuid"))
                .isEqualTo(trade.getOwnerAccount().getUuid().toString());
        assertThat(evidence.getString("owner.name")).isEqualTo("Owner");
        assertThat(evidence.getString("direction")).isEqualTo("SELL");
        assertThat(evidence.isBoolean("unlimited-owner")).isTrue();
        assertThat(evidence.getBoolean("unlimited-owner")).isTrue();
        assertThat(evidence.getString("price")).isEqualTo("12.50");
        assertThat(evidence.getLong("settlement-txn-id")).isEqualTo(4242L);
        assertThat(evidence.getString("sign.world-uuid"))
                .isEqualTo(world.getUID().toString());
        assertThat(evidence.getString("sign.world-name")).isEqualTo("market");
        assertThat(evidence.isInt("sign.x")).isTrue();
        assertThat(evidence.getInt("sign.x")).isEqualTo(10);
        assertThat(evidence.isInt("sign.y")).isTrue();
        assertThat(evidence.getInt("sign.y")).isEqualTo(64);
        assertThat(evidence.getInt("sign.z")).isEqualTo(-20);
        assertThat(evidence.getList("items")).isEqualTo(java.util.Arrays.asList(trade.getStock()));
        assertThat(evidence.getString("exception")).isEqualTo("java.lang.IllegalStateException: reverse failed");
        // Exactly what is outstanding, for whom, and the keys to look the money up by.
        assertThat(evidence.getString("owed-to")).isEqualTo("CLIENT");
        assertThat(evidence.getString("owed-to-player.uuid"))
                .isEqualTo(trade.getClient().getUniqueId().toString());
        assertThat(evidence.getString("owed-to-player.name")).isEqualTo("Buyer");
        assertThat(evidence.getString("settlement-result")).isEqualTo("SETTLED");
        assertThat(evidence.getList("owed-items")).isEqualTo(java.util.Arrays.asList(trade.getStock()));
        assertThat(evidence.getString("trade-id")).isEqualTo(trade.getTradeId().toString());
        assertThat(evidence.getString("dedup-key")).isEqualTo("chestshop:settle:" + trade.getTradeId());
    }

    @Test
    void outstandingGoodsOfAShopOwnerNameTheOwnerAndAnUnknownSettlementNamesNoOne() throws Exception {
        TradeRecoveryMapper mapper = mock(TradeRecoveryMapper.class);
        Transaction trade = trade();
        ItemStack[] owed = {item(Material.DIAMOND, 2)};

        TradeRecoveryService service = new TradeRecoveryService(mapper);
        service.recordOutstanding(
                trade,
                TradeRecoveryService.REASON_NOT_DELIVERED,
                EconomyService.SettleResult.SETTLED,
                TradeRecoveryService.Owed.SHOP_OWNER,
                owed,
                null);
        service.recordOutstanding(
                trade,
                TradeRecoveryService.REASON_SETTLEMENT_UNKNOWN,
                EconomyService.SettleResult.UNKNOWN,
                TradeRecoveryService.Owed.UNDECIDED,
                owed,
                null);

        var texts = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper, times(2)).insert(eq(trade.getTradeId().toString()), anyString(), texts.capture());
        var shopOwner = new YamlConfiguration();
        shopOwner.loadFromString(texts.getAllValues().get(0));
        assertThat(shopOwner.getString("owed-to")).isEqualTo("SHOP_OWNER");
        assertThat(shopOwner.getString("owed-to-player.name")).isEqualTo("Owner");
        assertThat(shopOwner.getString("owed-to-player.uuid"))
                .isEqualTo(trade.getOwnerAccount().getUuid().toString());
        var unknown = new YamlConfiguration();
        unknown.loadFromString(texts.getAllValues().get(1));
        assertThat(unknown.getString("reason")).isEqualTo("SETTLEMENT_OUTCOME_UNKNOWN");
        assertThat(unknown.getString("settlement-result")).isEqualTo("UNKNOWN");
        assertThat(unknown.getString("owed-to")).isEqualTo("UNDECIDED");
        assertThat(unknown.contains("owed-to-player")).isFalse();
        assertThat(unknown.getList("owed-items")).isEqualTo(java.util.Arrays.asList(owed));
        assertThat(unknown.getString("dedup-key")).isEqualTo("chestshop:settle:" + trade.getTradeId());
    }

    @Test
    void anInFlightTradeRecordsWhatTheShutdownDidWithItsHeldGoods() throws Exception {
        TradeRecoveryMapper mapper = mock(TradeRecoveryMapper.class);
        UUID tradeId = UUID.randomUUID();

        new TradeRecoveryService(mapper)
                .recordInFlight(
                        tradeId,
                        TradeRecoveryService.MONEY_IN_FLIGHT,
                        true,
                        false,
                        pending(),
                        null,
                        "RETURNED_TO_SOURCE");

        var evidenceText = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper).insert(eq(tradeId.toString()), anyString(), evidenceText.capture());
        var evidence = new YamlConfiguration();
        evidence.loadFromString(evidenceText.getValue());
        assertThat(evidence.getString("goods-disposition")).isEqualTo("RETURNED_TO_SOURCE");
    }

    @Test
    void evidenceOmitsSignAndExceptionWhenAbsent() throws Exception {
        TradeRecoveryMapper mapper = mock(TradeRecoveryMapper.class);
        Transaction trade = trade(); // no sign
        when(trade.getSettlementTxnId()).thenReturn(null); // settlement never recorded

        new TradeRecoveryService(mapper)
                .recordOutstanding(
                        trade,
                        TradeRecoveryService.REASON_NOT_DELIVERED,
                        EconomyService.SettleResult.SETTLED,
                        TradeRecoveryService.Owed.CLIENT,
                        trade.getStock(),
                        null);

        var evidenceText = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper).insert(eq(trade.getTradeId().toString()), anyString(), evidenceText.capture());
        var evidence = new YamlConfiguration();
        evidence.loadFromString(evidenceText.getValue());
        assertThat(evidence.contains("sign")).isFalse();
        assertThat(evidence.contains("exception")).isFalse();
        assertThat(evidence.get("settlement-txn-id")).isNull();
        assertThat(evidence.getBoolean("unlimited-owner", true)).isFalse();
        assertThat(evidence.getString("direction")).isEqualTo("BUY");
    }

    @Test
    void recordsCoordinatesWithoutALoadedWorld() {
        TradeRecoveryMapper mapper = mock(TradeRecoveryMapper.class);
        Transaction trade = trade();
        Sign sign = mock(Sign.class);
        when(sign.getLocation()).thenReturn(new Location(null, 1, 2, 3));
        when(trade.getSign()).thenReturn(sign);
        new TradeRecoveryService(mapper)
                .recordOutstanding(
                        trade,
                        TradeRecoveryService.REASON_NOT_DELIVERED,
                        EconomyService.SettleResult.SETTLED,
                        TradeRecoveryService.Owed.CLIENT,
                        trade.getStock(),
                        null);
        verify(mapper).insert(eq(trade.getTradeId().toString()), anyString(), contains("z: 3"));
    }

    @Test
    void recordsMissingLocationAndExceptionAndDoesNotThrowOnDatabaseFailure() {
        TradeRecoveryMapper mapper = mock(TradeRecoveryMapper.class);
        Transaction trade = trade();
        when(trade.isUnlimitedOwner()).thenReturn(true);
        doThrow(new IllegalStateException("disk full")).when(mapper).insert(anyString(), anyString(), anyString());
        assertThatCode(() -> new TradeRecoveryService(mapper)
                        .recordOutstanding(
                                trade,
                                TradeRecoveryService.REASON_NOT_DELIVERED,
                                EconomyService.SettleResult.SETTLED,
                                TradeRecoveryService.Owed.CLIENT,
                                trade.getStock(),
                                new IllegalStateException("reverse failed")))
                .doesNotThrowAnyException();
        verify(mapper).insert(eq(trade.getTradeId().toString()), anyString(), contains("reverse failed"));
    }

    private io.paradaux.chestshop.model.PendingTransaction pending() {
        var pending = mock(io.paradaux.chestshop.model.PendingTransaction.class);
        when(pending.getClient()).thenReturn(player("Buyer"));
        when(pending.getOwnerAccount()).thenReturn(new Account("Owner", UUID.randomUUID()));
        when(pending.getTransactionType()).thenReturn(Transaction.TransactionType.SELL);
        when(pending.getExactPrice()).thenReturn(new BigDecimal("12.50"));
        when(pending.isUnlimitedOwner()).thenReturn(true);
        when(pending.getStock()).thenReturn(new ItemStack[] {item(Material.DIAMOND, 5)});
        Sign sign = mock(Sign.class);
        when(sign.getLocation()).thenReturn(new Location(server.addSimpleWorld("flight"), 3, 70, -9));
        when(pending.getSign()).thenReturn(sign);
        return pending;
    }

    @Test
    void anInFlightTradeIsRecordedWithItsStateTradeIdAndTheLedgerDedupKeys() throws Exception {
        TradeRecoveryMapper mapper = mock(TradeRecoveryMapper.class);
        var pending = pending();
        UUID tradeId = UUID.randomUUID();

        new TradeRecoveryService(mapper)
                .recordInFlight(tradeId, TradeRecoveryService.MONEY_IN_FLIGHT, true, false, pending, 77L);

        var evidenceText = org.mockito.ArgumentCaptor.forClass(String.class);
        var recordedAt = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper).insert(eq(tradeId.toString()), recordedAt.capture(), evidenceText.capture());
        assertThat(Instant.parse(recordedAt.getValue())).isBeforeOrEqualTo(Instant.now());
        var evidence = new YamlConfiguration();
        evidence.loadFromString(evidenceText.getValue());
        assertThat(evidence.getString("reason")).isEqualTo("SHUTDOWN_TIMED_OUT_WITH_TRADE_IN_FLIGHT");
        assertThat(evidence.getString("state")).isEqualTo("MONEY_IN_FLIGHT");
        assertThat(evidence.getString("trade-id")).isEqualTo(tradeId.toString());
        assertThat(evidence.getString("dedup-key")).isEqualTo("chestshop:settle:" + tradeId);
        assertThat(evidence.getString("tax-dedup-key")).isEqualTo("chestshop:tax:" + tradeId);
        assertThat(evidence.isBoolean("goods-moved")).isTrue();
        assertThat(evidence.getBoolean("goods-moved")).isTrue();
        assertThat(evidence.isBoolean("money-settled")).isTrue();
        assertThat(evidence.getBoolean("money-settled")).isFalse();
        assertThat(evidence.getLong("settlement-txn-id")).isEqualTo(77L);
        assertThat(evidence.getString("player.name")).isEqualTo("Buyer");
        assertThat(evidence.getString("owner.name")).isEqualTo("Owner");
        assertThat(evidence.getString("direction")).isEqualTo("SELL");
        assertThat(evidence.getBoolean("unlimited-owner")).isTrue();
        assertThat(evidence.getString("price")).isEqualTo("12.50");
        assertThat(evidence.getString("sign.world-name")).isEqualTo("flight");
        assertThat(evidence.getInt("sign.x")).isEqualTo(3);
        assertThat(evidence.getInt("sign.y")).isEqualTo(70);
        assertThat(evidence.getInt("sign.z")).isEqualTo(-9);
        assertThat(evidence.getList("items")).isEqualTo(java.util.Arrays.asList(pending.getStock()));
    }

    @Test
    void anInFlightTradeWithNothingMovedSaysSoAndHasNoLedgerTransaction() throws Exception {
        TradeRecoveryMapper mapper = mock(TradeRecoveryMapper.class);
        var pending = pending();
        when(pending.getSign()).thenReturn(null);
        UUID tradeId = UUID.randomUUID();

        new TradeRecoveryService(mapper)
                .recordInFlight(tradeId, TradeRecoveryService.ECONOMY_CHECK, false, false, pending, null);

        var evidenceText = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper).insert(eq(tradeId.toString()), anyString(), evidenceText.capture());
        var evidence = new YamlConfiguration();
        evidence.loadFromString(evidenceText.getValue());
        assertThat(evidence.getString("state")).isEqualTo("ECONOMY_CHECK");
        assertThat(evidence.getBoolean("goods-moved", true)).isFalse();
        assertThat(evidence.get("settlement-txn-id")).isNull();
        assertThat(evidence.contains("sign")).isFalse();
    }

    @Test
    void anInFlightRecordNeverThrowsEvenWhenTheDatabaseIsGone() {
        TradeRecoveryMapper mapper = mock(TradeRecoveryMapper.class);
        doThrow(new IllegalStateException("closed")).when(mapper).insert(anyString(), anyString(), anyString());

        assertThatCode(() -> new TradeRecoveryService(mapper)
                        .recordInFlight(
                                UUID.randomUUID(), TradeRecoveryService.GOODS_PENDING, false, false, pending(), null))
                .doesNotThrowAnyException();
        verify(mapper).insert(anyString(), anyString(), contains("GOODS_PENDING"));
    }

    @Test
    void anInFlightRecordSurvivesBeingWrittenFromAnotherThreadThanTheOneThatBuiltTheTrade() throws Exception {
        var users = directory.resolve("users.db").toFile();
        var injector = Guice.createInjector(
                new DatabaseModule(users, directory.resolve("items.db").toFile()));
        var service = new TradeRecoveryService(injector.getInstance(TradeRecoveryMapper.class));
        var pending = pending();
        UUID tradeId = UUID.randomUUID();
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();

        Thread disabling = new Thread(() -> {
            try {
                service.recordInFlight(tradeId, TradeRecoveryService.REACTIONS_PENDING, true, true, pending, 5L);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        disabling.start();
        disabling.join(10_000);
        injector.getInstance(ChestShopDatabases.class).close();

        assertThat(failure.get()).isNull();
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + users);
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT trade_id FROM trade_recovery")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("trade_id")).isEqualTo(tradeId.toString());
        }
    }
}
