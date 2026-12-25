package io.paradaux.chestshop.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import io.paradaux.treasury.api.MarketApi;
import io.paradaux.treasury.api.market.ChestShopSaleRecord;
import io.paradaux.treasury.api.market.ChestShopShopRecord;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class OrderedMarketWriterTest {
    private static RuntimeException transientFailure() {
        return new RuntimeException("wrapped", new java.sql.SQLTransactionRollbackException("deadlock", "40001", 1213));
    }

    @Test
    void blockedDatabaseDoesNotBlockCallerAndLaterMutationsKeepTheirOrder() throws Exception {
        MarketApi database = mock(MarketApi.class);
        var shop = mock(ChestShopShopRecord.class);
        Thread caller = Thread.currentThread();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
                    assertThat(Thread.currentThread()).isNotSameAs(caller);
                    entered.countDown();
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    return null;
                })
                .when(database)
                .upsertShop(shop);
        try (var writer = new OrderedMarketWriter(database)) {
            try {
                writer.upsertShop(shop);
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                writer.updateShopStock("world", 1, 64, -1, 12, 100);
                writer.deactivateShop("world", 1, 64, -1);
                writer.setShopVisibility("world", 1, 64, -1, false);
                writer.setShopHologram("world", 1, 64, -1, false);
                assertThat(writer.summary()).startsWith("4 queued, oldest ");
                verify(database, never()).deactivateShop(anyString(), anyInt(), anyInt(), anyInt());
            } finally {
                release.countDown();
            }
            writer.awaitWrites();
            var order = inOrder(database);
            order.verify(database).upsertShop(shop);
            order.verify(database).updateShopStock("world", 1, 64, -1, 12, 100);
            order.verify(database).deactivateShop("world", 1, 64, -1);
            order.verify(database).setShopVisibility("world", 1, 64, -1, false);
            order.verify(database).setShopHologram("world", 1, 64, -1, false);
        }
    }

    @Test
    void anonymousRemovalChecksTheOldSignOffThreadBeforeItsReplacement() {
        MarketApi database = mock(MarketApi.class);
        var replacement = mock(ChestShopShopRecord.class);
        Thread caller = Thread.currentThread();
        var checked = new AtomicReference<Thread>();
        try (var writer = new OrderedMarketWriter(database)) {
            writer.deactivateIf("world", 3, 64, 0, () -> false);
            writer.deactivateIf("world", 4, 64, 0, () -> {
                checked.set(Thread.currentThread());
                return true;
            });
            writer.upsertShop(replacement);
            writer.awaitWrites();
            assertThat(checked.get()).isNotNull().isNotSameAs(caller);
            var order = inOrder(database);
            order.verify(database).deactivateShop("world", 4, 64, 0);
            order.verify(database).upsertShop(replacement);
            verifyNoMoreInteractions(database);
        }
    }

    @Test
    void saleEventRemainsOnTheCallingThread() {
        MarketApi database = mock(MarketApi.class);
        var sale = mock(ChestShopSaleRecord.class);
        Thread caller = Thread.currentThread();
        doAnswer(call -> {
                    assertThat(Thread.currentThread()).isSameAs(caller);
                    return null;
                })
                .when(database)
                .recordSale(sale);
        try (var writer = new OrderedMarketWriter(database)) {
            writer.recordSale(sale);
            verify(database).recordSale(sale);
        }
    }

    @Test
    void failedWriteDoesNotPoisonLaterWritesAndCloseDrainsThem() {
        MarketApi database = mock(MarketApi.class);
        var shop = mock(ChestShopShopRecord.class);
        UUID player = UUID.randomUUID();
        doThrow(new IllegalStateException("database unavailable"))
                .when(database)
                .upsertShop(shop);
        try (var writer = new OrderedMarketWriter(database)) {
            writer.upsertShop(shop);
            writer.setPreviewPreference(player, false);
        }
        verify(database).setPreviewPreference(player, false);
    }

    @Test
    void importsAreOrderedAndReportPersistenceFailures() {
        MarketApi database = mock(MarketApi.class);
        var shop = mock(ChestShopShopRecord.class);
        UUID player = UUID.randomUUID();
        try (var writer = new OrderedMarketWriter(database)) {
            writer.upsertShop(shop);
            writer.importShop(shop, false, true, null);
            writer.importPreviewPreference(player, false);
            var order = inOrder(database);
            order.verify(database).upsertShop(shop);
            order.verify(database).importShop(shop, false, true, null);
            order.verify(database).importPreviewPreference(player, false);
            doThrow(new IllegalStateException("database unavailable"))
                    .when(database)
                    .importPreviewPreference(player, true);
            assertThatThrownBy(() -> writer.importPreviewPreference(player, true))
                    .hasRootCauseInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void upsertResolved_resolvesAndWritesOnTheWorkerThread() {
        MarketApi database = mock(MarketApi.class);
        var shop = mock(ChestShopShopRecord.class);
        Thread caller = Thread.currentThread();
        AtomicReference<Thread> resolver = new AtomicReference<>();
        AtomicReference<Thread> writer = new AtomicReference<>();
        doAnswer(call -> {
                    writer.set(Thread.currentThread());
                    return null;
                })
                .when(database)
                .upsertShop(shop);
        try (var w = new OrderedMarketWriter(database)) {
            boolean written = w.upsertResolved(() -> {
                        resolver.set(Thread.currentThread());
                        return shop;
                    })
                    .join();
            assertThat(written).isTrue();
        }
        assertThat(resolver.get()).isNotNull().isNotSameAs(caller);
        assertThat(writer.get()).isSameAs(resolver.get());
        verify(database).upsertShop(shop);
    }

    @Test
    void upsertResolved_keepsFifoOrderWithNeighbouringMutations() {
        MarketApi database = mock(MarketApi.class);
        var shop = mock(ChestShopShopRecord.class);
        try (var w = new OrderedMarketWriter(database)) {
            w.deactivateShop("world", 1, 64, 1);
            var done = w.upsertResolved(() -> shop);
            w.deactivateShop("world", 2, 64, 2);
            assertThat(done.join()).isTrue();
            w.awaitWrites();
            var order = inOrder(database);
            order.verify(database).deactivateShop("world", 1, 64, 1);
            order.verify(database).upsertShop(shop);
            order.verify(database).deactivateShop("world", 2, 64, 2);
        }
    }

    @Test
    void upsertResolved_resolveRunsBehindEarlierQueuedWrites() throws Exception {
        MarketApi database = mock(MarketApi.class);
        var shop = mock(ChestShopShopRecord.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
                    entered.countDown();
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    return null;
                })
                .when(database)
                .deactivateShop("world", 1, 64, 1);
        AtomicReference<Boolean> resolved = new AtomicReference<>(false);
        try (var w = new OrderedMarketWriter(database)) {
            w.deactivateShop("world", 1, 64, 1);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var done = w.upsertResolved(() -> {
                resolved.set(true);
                return shop;
            });
            assertThat(done).isNotDone(); // the caller is not blocked, and the row waits its turn
            assertThat(resolved.get()).isFalse();
            release.countDown();
            assertThat(done.join()).isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void upsertResolved_nullRowCompletesFalseAndWritesNothing() {
        MarketApi database = mock(MarketApi.class);
        try (var w = new OrderedMarketWriter(database)) {
            assertThat(w.upsertResolved(() -> null).join()).isFalse();
        }
        verify(database, never()).upsertShop(any());
    }

    @Test
    void upsertResolved_throwingSupplierCompletesFalseWritesNothingAndLaterWritesStillRun() {
        MarketApi database = mock(MarketApi.class);
        var shop = mock(ChestShopShopRecord.class);
        try (var w = new OrderedMarketWriter(database)) {
            var failed = w.upsertResolved(() -> {
                throw new IllegalStateException("lookup failed");
            });
            assertThat(failed.join()).isFalse();
            assertThat(w.upsertResolved(() -> shop).join()).isTrue();
        }
        verify(database, times(1)).upsertShop(any());
        verify(database).upsertShop(shop);
    }

    @Test
    void upsertResolved_afterCloseCompletesFalse() {
        MarketApi database = mock(MarketApi.class);
        var w = new OrderedMarketWriter(database);
        w.close();
        assertThat(w.upsertResolved(() -> mock(ChestShopShopRecord.class)).join())
                .isFalse();
        verify(database, never()).upsertShop(any());
    }

    @Test
    void failedWriteIsRetriedWithinTheSameSlotAndKeepsOrder() {
        MarketApi database = mock(MarketApi.class);
        var shop = mock(ChestShopShopRecord.class);
        doThrow(transientFailure()).doNothing().when(database).upsertShop(shop);
        try (var writer = new OrderedMarketWriter(database, new long[] {0, 0})) {
            writer.upsertShop(shop);
            writer.deactivateShop("world", 1, 64, -1);
            writer.awaitWrites();
            var order = inOrder(database);
            order.verify(database, times(2)).upsertShop(shop);
            order.verify(database).deactivateShop("world", 1, 64, -1);
            assertThat(writer.summary()).contains("failed writes 0, failed sales 0");
        }
    }

    @Test
    void writeThatFailsAfterItsRetriesIsCountedAndReported() {
        MarketApi database = mock(MarketApi.class);
        doThrow(transientFailure()).when(database).updateShopStock("world", 1, 64, -1, 5, 9);
        var reported = new java.util.concurrent.atomic.AtomicInteger();
        try (var writer = new OrderedMarketWriter(database, new long[] {0, 0})) {
            writer.updateShopStock("world", 1, 64, -1, 5, 9, reported::incrementAndGet);
            writer.deactivateShop("world", 2, 64, -1); // later writes still run
            writer.awaitWrites();
            verify(database, times(3)).updateShopStock("world", 1, 64, -1, 5, 9);
            verify(database).deactivateShop("world", 2, 64, -1);
            assertThat(reported).hasValue(1);
            assertThat(writer.summary()).contains("failed writes 1, failed sales 0");
        }
    }

    @Test
    void failedSaleRecordIsCountedAndDoesNotReachTheCaller() {
        MarketApi database = mock(MarketApi.class);
        var sale = mock(ChestShopSaleRecord.class);
        doThrow(new IllegalStateException("down")).when(database).recordSale(sale);
        try (var writer = new OrderedMarketWriter(database, new long[] {0})) {
            writer.recordSale(sale);
            verify(database, times(1)).recordSale(sale); // not retried
            assertThat(writer.summary()).contains("failed writes 0, failed sales 1");
        }
    }

    private static ChestShopShopRecord shopAt(int x) {
        var shop = mock(ChestShopShopRecord.class);
        when(shop.world()).thenReturn("world");
        when(shop.signX()).thenReturn(x);
        when(shop.signY()).thenReturn(64);
        when(shop.signZ()).thenReturn(0);
        return shop;
    }

    @Test
    void backToBackWritesOfOneKindForOnePositionShareASlot() throws Exception {
        MarketApi database = mock(MarketApi.class);
        var blocker = shopAt(0);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
                    entered.countDown();
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    return null;
                })
                .when(database)
                .upsertShop(blocker);
        try (var writer = new OrderedMarketWriter(database)) {
            writer.upsertShop(blocker);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var first = shopAt(1);
            var last = shopAt(1);
            writer.upsertShop(first);
            for (int i = 0; i < 1000; i++) writer.updateShopStock("world", 1, 64, 0, i, 100);
            writer.upsertShop(last);
            for (int i = 0; i < 1000; i++) writer.deactivateShop("world", 2, 64, 0);
            // upsert, stock, upsert (same position, interleaved kinds keep order) and one deactivate.
            assertThat(writer.summary()).startsWith("4 queued, ");
            release.countDown();
            writer.awaitWrites();
            var order = inOrder(database);
            order.verify(database).upsertShop(first);
            order.verify(database).updateShopStock("world", 1, 64, 0, 999, 100);
            order.verify(database).upsertShop(last);
            order.verify(database).deactivateShop("world", 2, 64, 0);
            verify(database, times(1)).deactivateShop("world", 2, 64, 0);
        }
    }

    @Test
    void searchWaitForWritesGivesUpAfterTheTimeout() throws Exception {
        MarketApi database = mock(MarketApi.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
                    entered.countDown();
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    return null;
                })
                .when(database)
                .setShopVisibility("world", 1, 64, 0, true);
        try (var writer = new OrderedMarketWriter(database)) {
            writer.setShopVisibility("world", 1, 64, 0, true);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(writer.awaitWrites(50)).isFalse();
            release.countDown();
            assertThat(writer.awaitWrites(5_000)).isTrue();
        }
    }

    @Test
    void failureThatCannotSucceedOnASecondTryIsFinalAtOnce() {
        MarketApi database = mock(MarketApi.class);
        doThrow(new IllegalStateException("constraint")).when(database).updateShopStock("world", 1, 64, -1, 5, 9);
        var reported = new java.util.concurrent.atomic.AtomicInteger();
        try (var writer = new OrderedMarketWriter(database, new long[] {0, 0})) {
            writer.updateShopStock("world", 1, 64, -1, 5, 9, reported::incrementAndGet);
            writer.awaitWrites();
            verify(database, times(1)).updateShopStock("world", 1, 64, -1, 5, 9);
            assertThat(reported).hasValue(1);
            assertThat(writer.summary()).contains("failed writes 1");
        }
    }

    @Test
    void onlyADeadlockIsRetryable() {
        assertThat(OrderedMarketWriter.retryable(new RuntimeException(new java.sql.SQLException("x", "40001", 1213))))
                .isTrue();
        assertThat(OrderedMarketWriter.retryable(
                        new RuntimeException(new java.sql.SQLTransactionRollbackException("x"))))
                .isTrue();
        assertThat(OrderedMarketWriter.retryable(new RuntimeException(new java.sql.SQLException("x", "HY000", 1205))))
                .isFalse(); // lock wait timeout
        assertThat(OrderedMarketWriter.retryable(new RuntimeException(new java.sql.SQLTransientException("x"))))
                .isFalse(); // connection wait or statement timeout
        assertThat(OrderedMarketWriter.retryable(new RuntimeException(new java.sql.SQLException("x", "23000", 1062))))
                .isFalse();
        assertThat(OrderedMarketWriter.retryable(new IllegalStateException())).isFalse();
    }

    @Test
    void removalCheckRunsOnceEvenWhenTheDatabaseCallIsRetried() {
        MarketApi database = mock(MarketApi.class);
        doThrow(transientFailure()).doNothing().when(database).deactivateShop("world", 3, 64, 0);
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        try (var writer = new OrderedMarketWriter(database, new long[] {0, 0})) {
            writer.deactivateIf("world", 3, 64, 0, () -> {
                checks.incrementAndGet();
                return true;
            });
            writer.awaitWrites();
            verify(database, times(2)).deactivateShop("world", 3, 64, 0);
            assertThat(checks).hasValue(1);
        }
    }

    @Test
    void rowThatCannotBeResolvedIsCounted() throws Exception {
        MarketApi database = mock(MarketApi.class);
        try (var writer = new OrderedMarketWriter(database)) {
            assertThat(writer.upsertResolved(() -> {
                                throw new IllegalStateException("lookup failed");
                            })
                            .get(5, TimeUnit.SECONDS))
                    .isFalse();
            assertThat(writer.summary()).contains("failed writes 1");
        }
    }

    @Test
    void resolvedRowThatIsNullWritesNothing() throws Exception {
        MarketApi database = mock(MarketApi.class);
        try (var writer = new OrderedMarketWriter(database)) {
            assertThat(writer.upsertResolved(() -> null).get(5, TimeUnit.SECONDS))
                    .isFalse();
            verifyNoInteractions(database);
        }
    }

    @Test
    void resolvedRowThatCannotBeStoredCompletesFalse() throws Exception {
        MarketApi database = mock(MarketApi.class);
        var shop = shopAt(5);
        doThrow(new IllegalStateException("down")).when(database).upsertShop(shop);
        try (var writer = new OrderedMarketWriter(database, new long[] {0})) {
            assertThat(writer.upsertResolved(() -> shop).get(5, TimeUnit.SECONDS))
                    .isFalse();
        }
    }

    @Test
    void aCircularCauseChainEndsTheSearchForARetryableFailure() {
        var a = new RuntimeException("a");
        var b = new RuntimeException("b", a);
        a.initCause(b);
        assertThat(OrderedMarketWriter.retryable(a)).isFalse();
    }

    @Test
    void noRetryIsAttemptedOnceTheWriterIsClosing() throws Exception {
        MarketApi database = mock(MarketApi.class);
        var shop = shopAt(7);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
                    entered.countDown();
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    throw transientFailure();
                })
                .when(database)
                .upsertShop(shop);
        var writer = new OrderedMarketWriter(database, new long[] {0, 0});
        writer.upsertShop(shop);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        Thread closer = new Thread(writer::close);
        closer.start();
        Thread.sleep(200); // close() marks the writer as closing before it waits for the queue
        release.countDown();
        closer.join(5_000);
        verify(database, times(1)).upsertShop(shop);
    }

    @Test
    void writeQueuedAfterARemovalCheckKeepsItsOwnSlotAndRunsAfterIt() throws Exception {
        MarketApi database = mock(MarketApi.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var blocker = shopAt(0);
        doAnswer(call -> {
                    entered.countDown();
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    return null;
                })
                .when(database)
                .upsertShop(blocker);
        try (var writer = new OrderedMarketWriter(database)) {
            writer.upsertShop(blocker);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            writer.updateShopStock("world", 1, 64, 0, 1, 10); // queued first
            writer.deactivateIf("world", 1, 64, 0, () -> true);
            writer.updateShopStock("world", 1, 64, 0, 2, 10); // must not join the first slot
            release.countDown();
            writer.awaitWrites();
            var order = inOrder(database);
            order.verify(database).updateShopStock("world", 1, 64, 0, 1, 10);
            order.verify(database).deactivateShop("world", 1, 64, 0);
            order.verify(database).updateShopStock("world", 1, 64, 0, 2, 10);
        }
    }
}
