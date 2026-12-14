package io.paradaux.common.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class RefreshingCacheTest {

    /** Runs nothing until told to, so tests control exactly when "background" work happens. */
    private static final class ManualExecutor implements Executor {
        final Queue<Runnable> queue = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            queue.add(command);
        }

        void runAll() {
            Runnable r;
            while ((r = queue.poll()) != null) r.run();
        }
    }

    private final ManualExecutor executor = new ManualExecutor();
    private final AtomicLong now = new AtomicLong(1_000);
    private final AtomicInteger loads = new AtomicInteger();
    private final List<Throwable> errors = new ArrayList<>();
    private volatile String next = "v1";

    private RefreshingCache<String, String> cache(int maxEntries) {
        return new RefreshingCache<>(
                key -> {
                    loads.incrementAndGet();
                    return next;
                },
                executor,
                now::get,
                100,
                1_000,
                10,
                maxEntries,
                errors::add);
    }

    @Test
    void getAsyncColdReturnsFallbackAndLoadsOnlyOnTheExecutor() {
        RefreshingCache<String, String> c = cache(8);

        assertEquals("fb", c.getAsync("k", "fb"));
        assertEquals(0, loads.get(), "loader must not run on the caller thread");

        executor.runAll();
        assertEquals(1, loads.get());
        assertEquals("v1", c.getAsync("k", "fb"));
    }

    @Test
    void refreshIsSingleFlightPerKey() {
        RefreshingCache<String, String> c = cache(8);

        for (int i = 0; i < 50; i++) c.getAsync("k", null);
        assertEquals(1, executor.queue.size());
        c.getAsync("other", null);
        assertEquals(2, executor.queue.size());

        executor.runAll();
        assertEquals(2, loads.get());
    }

    @Test
    void freshHitDoesNotReloadAndStaleHitServesOldValueWhileRefreshing() {
        RefreshingCache<String, String> c = cache(8);
        c.getAsync("k", null);
        executor.runAll();

        now.addAndGet(99);
        assertEquals("v1", c.getAsync("k", null));
        assertEquals(0, executor.queue.size(), "still within the soft TTL");

        next = "v2";
        now.addAndGet(1);
        assertEquals("v1", c.getAsync("k", null), "stale value is served immediately");
        assertEquals(1, executor.queue.size());
        executor.runAll();
        assertEquals("v2", c.getAsync("k", null));
        assertEquals(2, loads.get());
    }

    @Test
    void valueIsNotServedPastTheHardTtl() {
        RefreshingCache<String, String> c = cache(8);
        c.getAsync("k", null);
        executor.runAll();

        now.addAndGet(1_000);
        assertEquals("fb", c.getAsync("k", "fb"));
        assertNull(c.peek("k"));
    }

    @Test
    void failedColdRefreshIsReportedAndLeavesNoEntry() {
        RefreshingCache<String, String> failing = new RefreshingCache<>(
                key -> {
                    throw new IllegalStateException("db down");
                },
                executor,
                now::get,
                100,
                1_000,
                10,
                8,
                errors::add);
        assertNull(failing.getAsync("k", null));
        executor.runAll();
        assertEquals(1, errors.size());
        assertEquals(0, failing.size());
    }

    @Test
    void failedRefreshOfExistingEntryRetainsValueUntilBackoffElapses() {
        AtomicInteger calls = new AtomicInteger();
        RefreshingCache<String, String> c = new RefreshingCache<>(
                key -> {
                    if (calls.incrementAndGet() > 1) throw new IllegalStateException("db down");
                    return "good";
                },
                executor,
                now::get,
                100,
                1_000,
                10,
                8,
                errors::add);
        c.getAsync("k", null);
        executor.runAll();

        now.addAndGet(100);
        assertEquals("good", c.getAsync("k", null));
        executor.runAll(); // refresh fails
        assertEquals(1, errors.size());

        // Backed off for one soft TTL: no new load is scheduled, old value still served.
        assertEquals("good", c.getAsync("k", null));
        assertEquals(0, executor.queue.size());

        now.addAndGet(100);
        assertEquals("good", c.getAsync("k", null));
        assertEquals(1, executor.queue.size());
    }

    @Test
    void nullResultsAreCachedForTheNegativeTtl() {
        RefreshingCache<String, String> c = new RefreshingCache<>(
                key -> {
                    loads.incrementAndGet();
                    return null;
                },
                executor,
                now::get,
                100,
                1_000,
                10,
                8,
                errors::add);

        assertNull(c.getBlocking("k"));
        assertNull(c.getBlocking("k"));
        assertEquals(1, loads.get());

        now.addAndGet(10);
        assertNull(c.getBlocking("k"));
        assertEquals(2, loads.get());
    }

    @Test
    void getBlockingLoadsOnColdKeyThenServesWithoutLoading() {
        RefreshingCache<String, String> c = cache(8);

        assertEquals("v1", c.getBlocking("k"));
        assertEquals("v1", c.getBlocking("k"));
        assertEquals(1, loads.get());
        assertEquals(0, executor.queue.size());
    }

    @Test
    void getBlockingServesStaleAndRefreshesInBackground() {
        RefreshingCache<String, String> c = cache(8);
        c.getBlocking("k");

        next = "v2";
        now.addAndGet(100);
        assertEquals("v1", c.getBlocking("k"));
        assertEquals(1, executor.queue.size());
        executor.runAll();
        assertEquals("v2", c.getBlocking("k"));
    }

    @Test
    void getBlockingReloadsSynchronouslyOnceExpired() {
        RefreshingCache<String, String> c = cache(8);
        c.getBlocking("k");

        next = "v2";
        now.addAndGet(1_000);
        assertEquals("v2", c.getBlocking("k"));
    }

    @Test
    void getBlockingPropagatesLoaderFailure() {
        RefreshingCache<String, String> c = new RefreshingCache<>(
                key -> {
                    throw new IllegalStateException("boom");
                },
                executor,
                now::get,
                100,
                1_000,
                10,
                8,
                errors::add);

        assertThrows(IllegalStateException.class, () -> c.getBlocking("k"));
        assertEquals(1, errors.size());
    }

    @Test
    void sizeIsBoundedLeastRecentlyUsedFirst() {
        RefreshingCache<String, String> c = cache(2);
        c.getBlocking("a");
        c.getBlocking("b");
        c.getBlocking("a"); // a is now most recent
        c.getBlocking("c"); // evicts b

        assertEquals(2, c.size());
        assertEquals("v1", c.peek("a"));
        assertNull(c.peek("b"));
        assertEquals("v1", c.peek("c"));
    }

    @Test
    void invalidateAndInvalidateAllDropEntries() {
        RefreshingCache<String, String> c = cache(8);
        c.getBlocking("a");
        c.getBlocking("b");

        c.invalidate("a");
        assertNull(c.peek("a"));
        assertEquals("v1", c.peek("b"));

        c.invalidateAll();
        assertEquals(0, c.size());
    }

    @Test
    void rejectedExecutorFallsBackWithoutWedgingSingleFlight() {
        AtomicInteger rejections = new AtomicInteger();
        Executor rejecting = r -> {
            rejections.incrementAndGet();
            throw new RejectedExecutionException("shutting down");
        };
        RefreshingCache<String, String> c =
                new RefreshingCache<>(key -> "v", rejecting, now::get, 100, 1_000, 10, 8, errors::add);

        assertEquals("fb", c.getAsync("k", "fb"));
        assertEquals("fb", c.getAsync("k", "fb"));
        assertEquals(2, rejections.get(), "a rejected refresh must not stay marked in flight");
        assertEquals(2, errors.size());
    }

    @Test
    void constructorRejectsInvalidBounds() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new RefreshingCache<String, String>(k -> k, executor, now::get, 1, 2, 1, 0, errors::add));
        assertThrows(
                IllegalArgumentException.class,
                () -> new RefreshingCache<String, String>(k -> k, executor, now::get, 5, 2, 1, 4, errors::add));
    }

    @Test
    void theSmallestLegalCacheHoldsOneEntryAndASoftTtlEqualToTheHardTtlIsAllowed() {
        RefreshingCache<String, String> c =
                new RefreshingCache<>(k -> "v-" + k, executor, now::get, 50, 50, 10, 1, errors::add);

        c.put("a", "1");
        c.put("b", "2");

        assertEquals(1, c.size());
        assertNull(c.peek("a"));
        assertEquals("2", c.peek("b"));
        // Equal TTLs: the value is served until exactly that age, then neither served nor refreshed from.
        now.addAndGet(49);
        assertEquals("2", c.peek("b"));
        now.addAndGet(1);
        assertNull(c.peek("b"));
    }

    @Test
    void putSeedsAnEntryThatIsServedWithoutAnyLoad() {
        RefreshingCache<String, String> c = cache(8);

        c.put("k", "seeded");

        assertEquals("seeded", c.getAsync("k", "fb"));
        assertEquals("seeded", c.getBlocking("k"));
        assertEquals(0, loads.get());
        assertEquals(0, executor.queue.size());
    }
}
