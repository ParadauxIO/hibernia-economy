package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * When a {@link RefreshingSnapshot} loads, what readers get meanwhile, and how
 * long it rests between loads. Time is a counter the test advances, and loads run
 * when the test says so, so nothing here depends on timing.
 */
class RefreshingSnapshotTest {

    private static final Duration REFRESH = Duration.ofMinutes(10);
    private static final Duration RETRY = Duration.ofMinutes(2);
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final int REST_FACTOR = 20;

    private final AtomicLong nanos = new AtomicLong(1_000);
    private final ManualExecutor executor = new ManualExecutor();
    private final AtomicInteger loads = new AtomicInteger();

    /** Runs a load at once, or holds it until the test runs it. */
    private static final class ManualExecutor implements Executor {
        private final Deque<Runnable> held = new ArrayDeque<>();
        private boolean holding;

        @Override
        public void execute(Runnable load) {
            if (holding) {
                held.add(load);
            } else {
                load.run();
            }
        }

        void hold() {
            holding = true;
        }

        void runHeld() {
            while (!held.isEmpty()) {
                held.poll().run();
            }
        }
    }

    private void advance(Duration time) {
        nanos.addAndGet(time.toNanos());
    }

    /** A loader that returns {@code v1}, {@code v2}, … and counts its calls. */
    private String next() {
        return "v" + loads.incrementAndGet();
    }

    private RefreshingSnapshot<String> snapshot(Supplier<String> loader) {
        return snapshot(loader, executor, WAIT);
    }

    private RefreshingSnapshot<String> snapshot(Supplier<String> loader, Executor on, Duration maxWait) {
        return new RefreshingSnapshot<>("test value", loader, on, nanos::get, REFRESH, RETRY, maxWait, REST_FACTOR);
    }

    @Test
    void theFirstReadLoads_andLaterReadsReuseTheValue() {
        RefreshingSnapshot<String> snapshot = snapshot(this::next);

        assertThat(snapshot.get()).isEqualTo("v1");
        advance(REFRESH.minusNanos(1));
        assertThat(snapshot.get()).isEqualTo("v1");

        assertThat(loads).hasValue(1);
    }

    @Test
    void aReadAfterTheRefreshIntervalGetsTheHeldValue_andStartsOneReload() {
        RefreshingSnapshot<String> snapshot = snapshot(this::next);
        snapshot.get();
        advance(REFRESH);
        executor.hold();

        assertThat(snapshot.get()).isEqualTo("v1");
        assertThat(snapshot.get()).isEqualTo("v1");
        assertThat(executor.held).hasSize(1);
        assertThat(loads).hasValue(1);

        executor.runHeld();
        assertThat(snapshot.get()).isEqualTo("v2");
        assertThat(loads).hasValue(2);
    }

    @Test
    void aSlowLoadStretchesThePauseBeforeTheNextOne() {
        Duration loadTime = Duration.ofMinutes(1);
        RefreshingSnapshot<String> snapshot = snapshot(() -> {
            advance(loadTime);
            return next();
        });
        snapshot.get();
        Duration stretched = loadTime.multipliedBy(REST_FACTOR);
        assertThat(stretched).isGreaterThan(REFRESH);

        advance(stretched.minusNanos(1));
        snapshot.get();
        assertThat(loads).hasValue(1);

        advance(Duration.ofNanos(1));
        assertThat(snapshot.get()).isEqualTo("v1");
        assertThat(loads).hasValue(2);
        assertThat(snapshot.get()).isEqualTo("v2");
    }

    @Test
    void aFailedReloadKeepsTheHeldValue_andIsTriedAgainAfterTheRetryPause() {
        RefreshingSnapshot<String> snapshot = snapshot(() -> {
            if (loads.incrementAndGet() == 2) {
                throw new IllegalStateException("the source is down");
            }
            return "v" + loads.get();
        });
        snapshot.get();
        advance(REFRESH);

        assertThat(snapshot.get()).isEqualTo("v1");
        assertThat(loads).hasValue(2);
        advance(RETRY.minusNanos(1));
        assertThat(snapshot.get()).isEqualTo("v1");
        assertThat(loads).hasValue(2);

        advance(Duration.ofNanos(1));
        assertThat(snapshot.get()).isEqualTo("v1");
        assertThat(loads).hasValue(3);
        assertThat(snapshot.get()).isEqualTo("v3");
    }

    @Test
    void aFailedFirstLoadIsReported_andNotRepeatedUntilTheRetryPauseHasPassed() {
        IllegalStateException down = new IllegalStateException("the source is down");
        RefreshingSnapshot<String> snapshot = snapshot(() -> {
            if (loads.incrementAndGet() == 1) {
                throw down;
            }
            return "v" + loads.get();
        });

        assertThatThrownBy(snapshot::get)
                .isInstanceOf(RefreshingSnapshot.Unavailable.class)
                .hasCause(down);
        advance(RETRY.minusNanos(1));
        assertThatThrownBy(snapshot::get)
                .isInstanceOf(RefreshingSnapshot.Unavailable.class)
                .hasNoCause();
        assertThat(loads).hasValue(1);

        advance(Duration.ofNanos(1));
        assertThat(snapshot.get()).isEqualTo("v2");
    }

    @Test
    void aSlowFailedLoadStretchesTheRetryPause() {
        Duration loadTime = Duration.ofMinutes(1);
        RefreshingSnapshot<String> snapshot = snapshot(() -> {
            advance(loadTime);
            if (loads.incrementAndGet() == 1) {
                throw new IllegalStateException("timed out");
            }
            return "v" + loads.get();
        });
        assertThatThrownBy(snapshot::get).isInstanceOf(RefreshingSnapshot.Unavailable.class);

        advance(loadTime.multipliedBy(REST_FACTOR).minusNanos(1));
        assertThatThrownBy(snapshot::get).isInstanceOf(RefreshingSnapshot.Unavailable.class);
        assertThat(loads).hasValue(1);

        advance(Duration.ofNanos(1));
        assertThat(snapshot.get()).isEqualTo("v2");
    }

    @Test
    void aLoaderThatReturnsNothingIsAFailedLoad() {
        RefreshingSnapshot<String> snapshot = snapshot(() -> loads.incrementAndGet() == 1 ? null : "v2");

        assertThatThrownBy(snapshot::get)
                .isInstanceOf(RefreshingSnapshot.Unavailable.class)
                .hasCauseInstanceOf(NullPointerException.class);
        advance(RETRY);
        assertThat(snapshot.get()).isEqualTo("v2");
    }

    @Test
    void aReaderStopsWaitingAfterMaxWait_andTheLoadIsStillKept() {
        executor.hold();
        RefreshingSnapshot<String> snapshot = snapshot(this::next, executor, Duration.ofMillis(30));

        assertThatThrownBy(snapshot::get)
                .isInstanceOf(RefreshingSnapshot.Unavailable.class)
                .hasMessageContaining("still loading");
        assertThatThrownBy(snapshot::get).isInstanceOf(RefreshingSnapshot.Unavailable.class);
        assertThat(executor.held).hasSize(1);

        executor.runHeld();
        assertThat(snapshot.get()).isEqualTo("v1");
        assertThat(loads).hasValue(1);
    }

    @Test
    void readersThatArriveDuringTheFirstLoadWaitForThatLoad() throws Exception {
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService loader = Executors.newSingleThreadExecutor();
        ExecutorService readers = Executors.newFixedThreadPool(4);
        try {
            RefreshingSnapshot<String> snapshot = snapshot(
                    () -> {
                        loading.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                        }
                        return next();
                    },
                    loader,
                    Duration.ofSeconds(30));

            List<Future<String>> reads = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                reads.add(readers.submit(snapshot::get));
            }
            assertThat(loading.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(reads).noneMatch(Future::isDone);
            release.countDown();

            for (Future<String> read : reads) {
                assertThat(read.get(30, TimeUnit.SECONDS)).isEqualTo("v1");
            }
            assertThat(loads).hasValue(1);
        } finally {
            release.countDown();
            readers.shutdownNow();
            loader.shutdownNow();
        }
    }

    @Test
    void aLoadTheExecutorRefusesIsAFailedLoad() {
        AtomicInteger offered = new AtomicInteger();
        Executor refusingOnce = load -> {
            if (offered.incrementAndGet() == 1) {
                throw new RejectedExecutionException("shut down");
            }
            load.run();
        };
        RefreshingSnapshot<String> snapshot = snapshot(this::next, refusingOnce, WAIT);

        assertThatThrownBy(snapshot::get)
                .isInstanceOf(RefreshingSnapshot.Unavailable.class)
                .hasCauseInstanceOf(RejectedExecutionException.class);
        assertThat(loads).hasValue(0);

        advance(RETRY);
        assertThat(snapshot.get()).isEqualTo("v1");
    }

    @Test
    void clearDropsTheHeldValue_andALoadStartedBeforeItIsNotKept() {
        RefreshingSnapshot<String> snapshot = snapshot(this::next);
        snapshot.get();
        advance(REFRESH);
        executor.hold();
        snapshot.get();
        assertThat(executor.held).hasSize(1);

        snapshot.clear();
        executor.holding = false;
        assertThat(snapshot.get()).isEqualTo("v2");

        executor.runHeld();
        assertThat(loads).hasValue(3);
        assertThat(snapshot.get()).isEqualTo("v2");
        advance(REFRESH.minusNanos(1));
        snapshot.get();
        assertThat(loads).hasValue(3);
    }
}
