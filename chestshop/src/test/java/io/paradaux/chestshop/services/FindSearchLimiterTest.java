package io.paradaux.chestshop.services;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class FindSearchLimiterTest {
    private static final long COOLDOWN = 2_500;

    @Test
    void oneSearchInFlightAndACooldownPerPlayer() {
        var now = new AtomicLong(1_000);
        var limiter = new FindSearchLimiter(now::get, () -> COOLDOWN);
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();

        assertThat(limiter.tryStart(a)).isTrue();
        assertThat(limiter.tryStart(a)).isFalse(); // still running
        assertThat(limiter.tryStart(b)).isTrue(); // other players are independent
        limiter.finish(a);
        now.addAndGet(COOLDOWN - 1);
        assertThat(limiter.tryStart(a)).isFalse(); // cooling down
        now.addAndGet(1);
        assertThat(limiter.tryStart(a)).isTrue();
    }

    @Test
    void cooldownOfZeroTurnsThePauseOffButKeepsOneSearchInFlight() {
        var limiter = new FindSearchLimiter(() -> 1_000L, () -> 0L);
        UUID a = UUID.randomUUID();

        assertThat(limiter.tryStart(a)).isTrue();
        assertThat(limiter.tryStart(a)).isFalse(); // one search at a time
        limiter.finish(a);
        assertThat(limiter.tryStart(a)).isTrue(); // no pause between searches
        limiter.finish(a);
        assertThat(limiter.tryStart(a)).isTrue();
    }

    @Test
    void aNegativeValueBehavesAsZero() {
        var limiter = new FindSearchLimiter(() -> 1_000L, () -> -5L);
        UUID a = UUID.randomUUID();
        assertThat(limiter.tryStart(a)).isTrue();
        limiter.finish(a);
        assertThat(limiter.tryStart(a)).isTrue();
    }

    @Test
    void theCooldownIsReadOnEachSearchSoAReloadApplies() {
        var now = new AtomicLong(1_000);
        var cooldown = new AtomicLong(COOLDOWN);
        var limiter = new FindSearchLimiter(now::get, cooldown::get);
        UUID a = UUID.randomUUID();
        assertThat(limiter.tryStart(a)).isTrue();
        limiter.finish(a);
        assertThat(limiter.tryStart(a)).isFalse();
        cooldown.set(0);
        assertThat(limiter.tryStart(a)).isTrue();
    }

    @Test
    void oldEntriesArePrunedWhileRecentOnesRemain() {
        var now = new AtomicLong(0);
        var limiter = new FindSearchLimiter(now::get, () -> COOLDOWN);
        for (int i = 0; i < 600; i++) {
            UUID player = UUID.randomUUID();
            assertThat(limiter.tryStart(player)).isTrue();
            limiter.finish(player);
            now.addAndGet(COOLDOWN);
        }
        for (int i = 0; i < 600; i++) { // none of these has cooled down, so none is pruned
            UUID player = UUID.randomUUID();
            assertThat(limiter.tryStart(player)).isTrue();
            limiter.finish(player);
        }
    }

    @Test
    void bundledDefaultsAreTwoAndAHalfSecondsAndTwoSeconds() {
        var config = io.paradaux.chestshop.support.TestConfigs.defaults();
        assertThat(config.getFindSearchCooldownMillis()).isEqualTo(2_500L);
        assertThat(config.getFindQueueWaitMillis()).isEqualTo(2_000L);
    }
}
