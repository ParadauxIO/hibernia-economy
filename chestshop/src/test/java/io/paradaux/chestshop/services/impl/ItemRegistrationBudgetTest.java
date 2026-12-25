package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The per-player budget for new item codes (ADT-312). */
class ItemRegistrationBudgetTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final AtomicInteger limit = new AtomicInteger(3);
    private final ItemRegistrationBudget budget = new ItemRegistrationBudget(limit::get, now::get);

    @Test
    void grantsTheLimitThenRefuses() {
        UUID player = UUID.randomUUID();

        assertThat(budget.tryAcquire(player)).isTrue();
        assertThat(budget.tryAcquire(player)).isTrue();
        assertThat(budget.tryAcquire(player)).isTrue();
        assertThat(budget.tryAcquire(player)).isFalse();
        assertThat(budget.hasRoom(player)).isFalse();
    }

    @Test
    void hasRoomIsTrueWhileTheBudgetIsPartlyUsed() {
        UUID player = UUID.randomUUID();
        budget.tryAcquire(player);

        assertThat(budget.hasRoom(player)).isTrue();
    }

    @Test
    void hasRoomUsesNothing() {
        UUID player = UUID.randomUUID();

        for (int i = 0; i < 10; i++) {
            assertThat(budget.hasRoom(player)).isTrue();
        }
        assertThat(budget.tryAcquire(player)).isTrue();
        assertThat(budget.tracked()).isEqualTo(1);
    }

    @Test
    void eachPlayerHasTheirOwnBudget() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        for (int i = 0; i < 3; i++) {
            budget.tryAcquire(first);
        }

        assertThat(budget.tryAcquire(first)).isFalse();
        assertThat(budget.tryAcquire(second)).isTrue();
    }

    @Test
    void theBudgetRefillsWhenTheMinuteEnds() {
        UUID player = UUID.randomUUID();
        for (int i = 0; i < 3; i++) {
            budget.tryAcquire(player);
        }

        now.addAndGet(ItemRegistrationBudget.WINDOW_MILLIS - 1);
        assertThat(budget.tryAcquire(player)).isFalse();
        now.addAndGet(1);
        assertThat(budget.hasRoom(player)).isTrue();
        assertThat(budget.tryAcquire(player)).isTrue();
    }

    @Test
    void idlePlayersAreDroppedAfterTheirWindowEnds() {
        for (int i = 0; i < 50; i++) {
            budget.tryAcquire(UUID.randomUUID());
        }
        assertThat(budget.tracked()).isEqualTo(50);

        now.addAndGet(ItemRegistrationBudget.WINDOW_MILLIS);
        budget.tryAcquire(UUID.randomUUID());

        assertThat(budget.tracked()).isEqualTo(1);
    }

    @Test
    void aLimitOfZeroOrLessTracksAndRefusesNothing() {
        limit.set(0);
        UUID player = UUID.randomUUID();

        for (int i = 0; i < 100; i++) {
            assertThat(budget.tryAcquire(player)).isTrue();
        }
        assertThat(budget.hasRoom(player)).isTrue();
        assertThat(budget.tracked()).isZero();
        assertThat(ItemRegistrationBudget.unlimited().tryAcquire(player)).isTrue();
    }

    @Test
    void aLoweredLimitAppliesToTheCurrentWindow() {
        UUID player = UUID.randomUUID();
        budget.tryAcquire(player);
        budget.tryAcquire(player);
        limit.set(2);

        assertThat(budget.tryAcquire(player)).isFalse();
    }

    @Test
    void concurrentCallersNeverGetMoreThanTheLimit() throws Exception {
        limit.set(20);
        UUID player = UUID.randomUUID();
        int threads = 8;
        AtomicInteger granted = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        java.util.List<java.util.concurrent.Future<Void>> futures = new java.util.ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 20; i++) {
                        if (budget.tryAcquire(player)) {
                            granted.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (java.util.concurrent.Future<Void> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(granted).hasValue(20);
    }
}
