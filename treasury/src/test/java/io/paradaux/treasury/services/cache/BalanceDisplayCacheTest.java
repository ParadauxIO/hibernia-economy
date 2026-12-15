package io.paradaux.treasury.services.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

class BalanceDisplayCacheTest {
    private final AtomicLong clock = new AtomicLong();

    @SuppressWarnings("unchecked")
    private final Function<List<UUID>, Map<UUID, BigDecimal>> loader = mock(Function.class);

    private final BalanceDisplayCache cache = new BalanceDisplayCache(loader, mock(Logger.class), clock::get);
    private final UUID player = UUID.randomUUID();

    @Test
    void coldAndRepeatedReadsNeverLoadAndRefreshIsThrottled() {
        when(loader.apply(List.of(player))).thenReturn(Map.of(player, new BigDecimal("42.50")));
        assertThat(cache.getCachedBalance(player)).isNull();
        assertThat(cache.getCachedBalance(player)).isNull();
        verifyNoInteractions(loader);
        cache.run();
        for (int i = 0; i < 100; i++) assertThat(cache.getCachedBalance(player)).isEqualByComparingTo("42.50");
        clock.set(4999);
        cache.run();
        verify(loader).apply(List.of(player));
        clock.set(5000);
        when(loader.apply(List.of(player))).thenReturn(Map.of(player, new BigDecimal("99.00")));
        assertThat(cache.getCachedBalance(player)).isEqualByComparingTo("42.50");
        cache.run();
        assertThat(cache.getCachedBalance(player)).isEqualByComparingTo("99.00");
        verify(loader, times(2)).apply(List.of(player));
    }

    @Test
    void failuresRetainValuesAndBackOffIncludingColdFailures() {
        when(loader.apply(List.of(player))).thenThrow(new IllegalStateException("offline"));
        cache.getCachedBalance(player);
        cache.run();
        assertThat(cache.getCachedBalance(player)).isNull();
        cache.run();
        verify(loader).apply(List.of(player));
        clock.set(5000);
        doReturn(Map.of(player, BigDecimal.TEN)).when(loader).apply(List.of(player));
        cache.run();
        clock.set(10000);
        when(loader.apply(List.of(player))).thenThrow(new IllegalStateException("offline"));
        cache.run();
        assertThat(cache.getCachedBalance(player)).isEqualByComparingTo("10");
        cache.run();
        verify(loader, times(3)).apply(List.of(player));
    }

    @Test
    void capacityAndBatchSizesAreBoundedAndIdlePlayersAreRemoved() {
        when(loader.apply(any())).thenAnswer(call -> {
            List<UUID> ids = call.getArgument(0);
            assertThat(ids).hasSizeLessThanOrEqualTo(256);
            return ids.stream().collect(java.util.stream.Collectors.toMap(id -> id, id -> BigDecimal.ONE));
        });
        for (int i = 0; i < 2048; i++) cache.getCachedBalance(new UUID(0, i));
        assertThat(cache.getCachedBalance(player)).isNull();
        cache.run();
        verify(loader, times(8)).apply(any());
        clock.set(60000);
        cache.run();
        verifyNoMoreInteractions(loader);
        cache.getCachedBalance(player);
        cache.run();
        assertThat(cache.getCachedBalance(player)).isEqualByComparingTo("1");
    }

    @Test
    void slowLoadDoesNotBlockReadsOrDuplicateWorkAndCloseDiscardsResult() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(loader.apply(any())).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return Map.of(player, BigDecimal.TEN);
        });
        cache.getCachedBalance(player);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var refresh = executor.submit(cache);
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                var render = executor.submit(() -> {
                    cache.run();
                    return cache.getCachedBalance(player);
                });
                assertThat(render.get(1, TimeUnit.SECONDS)).isNull();
                cache.close();
            } finally {
                release.countDown();
            }
            refresh.get(5, TimeUnit.SECONDS);
        }
        assertThat(cache.getCachedBalance(player)).isNull();
        cache.run();
        verify(loader).apply(List.of(player));
    }
}
