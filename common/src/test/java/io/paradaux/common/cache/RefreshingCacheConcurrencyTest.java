package io.paradaux.common.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.Test;

/**
 * The cache's guarantees under real contention: every test releases its threads together from a
 * latch and asserts an invariant that must hold for <em>every</em> interleaving (so none of them is
 * timing-dependent, and none sleeps).
 */
class RefreshingCacheConcurrencyTest {

    private static final int THREADS = 32;
    private static final long WAIT_SECONDS = 20;

    /** A manual executor that is safe to call from many threads, so a test decides when a refresh runs. */
    private static final class QueueExecutor implements java.util.concurrent.Executor {
        final Queue<Runnable> queue = new ConcurrentLinkedQueue<>();

        @Override
        public void execute(Runnable command) {
            queue.add(command);
        }

        void runAll() {
            Runnable next;
            while ((next = queue.poll()) != null) next.run();
        }
    }

    /** Run {@code body} on {@code count} threads that all start at the same moment. */
    private static void race(int count, IntConsumer body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        try {
            CountDownLatch ready = new CountDownLatch(count);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int index = i;
                done.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    body.accept(index);
                    return null;
                }));
            }
            assertTrue(ready.await(WAIT_SECONDS, TimeUnit.SECONDS), "threads did not start");
            go.countDown();
            for (Future<?> f : done) {
                try {
                    f.get(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    throw new AssertionError("a racing thread failed", e.getCause());
                } catch (TimeoutException e) {
                    throw new AssertionError("a racing thread hung", e);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void manyThreadsLookingUpTheSameColdKeyScheduleExactlyOneRefresh() throws Exception {
        QueueExecutor executor = new QueueExecutor();
        AtomicInteger loads = new AtomicInteger();
        RefreshingCache<String, String> cache = new RefreshingCache<>(
                key -> {
                    loads.incrementAndGet();
                    return "v";
                },
                executor,
                () -> 1_000L,
                100,
                1_000,
                10,
                8,
                e -> {});

        race(THREADS, i -> assertNull(cache.getAsync("k", null)));

        assertEquals(1, executor.queue.size(), "single-flight: one scheduled load for the key");
        assertEquals(0, loads.get(), "no caller ever ran the loader");
        executor.runAll();
        assertEquals(1, loads.get());
        assertEquals("v", cache.getAsync("k", null));
    }

    @Test
    void aLoadStillRunningWhileEveryCallerReturnsIsNeverStartedASecondTime() throws Exception {
        // A real worker, held inside the loader until every caller has already come back.
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch inLoader = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger loads = new AtomicInteger();
            RefreshingCache<String, String> cache = new RefreshingCache<>(
                    key -> {
                        loads.incrementAndGet();
                        inLoader.countDown();
                        try {
                            release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return "loaded";
                    },
                    worker,
                    () -> 1_000L,
                    100,
                    1_000,
                    10,
                    8,
                    e -> {});
            cache.getAsync("k", null); // starts the load
            assertTrue(inLoader.await(WAIT_SECONDS, TimeUnit.SECONDS));

            race(THREADS, i -> assertNull(cache.getAsync("k", null)));

            assertEquals(1, loads.get(), "callers arriving mid-load must join it, not start another");
            release.countDown();
            worker.shutdown();
            assertTrue(worker.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS));
            assertEquals("loaded", cache.getAsync("k", null));
            assertEquals(1, loads.get());
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void aStaleEntryUnderContentionIsServedToEveryoneAndRefreshedOnce() throws Exception {
        QueueExecutor executor = new QueueExecutor();
        AtomicLong now = new AtomicLong(1_000);
        AtomicInteger loads = new AtomicInteger();
        RefreshingCache<String, String> cache = new RefreshingCache<>(
                key -> "v" + loads.incrementAndGet(), executor, now::get, 100, 1_000, 10, 8, e -> {});
        cache.put("k", "old");
        now.addAndGet(150); // past the soft TTL, inside the hard one
        List<String> seen = new CopyOnWriteArrayList<>();

        race(THREADS, i -> seen.add(cache.getAsync("k", "fallback")));

        assertEquals(THREADS, seen.size());
        assertTrue(seen.stream().allMatch("old"::equals), "stale-while-revalidate: nobody sees the fallback");
        assertEquals(1, executor.queue.size());
        executor.runAll();
        assertEquals(1, loads.get());
        assertEquals("v1", cache.getAsync("k", null));
    }

    @Test
    void aFailingRefreshUnderContentionIsAttemptedOnceAndThenBacksOff() throws Exception {
        QueueExecutor executor = new QueueExecutor();
        AtomicLong now = new AtomicLong(1_000);
        AtomicInteger attempts = new AtomicInteger();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        RefreshingCache<String, String> cache = new RefreshingCache<>(
                key -> {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("db down");
                },
                executor,
                now::get,
                100,
                1_000,
                10,
                8,
                errors::add);
        cache.put("k", "kept");
        now.addAndGet(150);
        cache.getAsync("k", null);
        executor.runAll(); // the one failed attempt
        assertEquals(1, attempts.get());

        race(THREADS, i -> assertEquals("kept", cache.getAsync("k", null)));

        assertEquals(0, executor.queue.size(), "within the back-off window nobody retries");
        assertEquals(1, attempts.get());
        assertEquals(1, errors.size());
        now.addAndGet(100); // the back-off (one soft TTL) is over
        race(THREADS, i -> assertEquals("kept", cache.getAsync("k", null)));
        assertEquals(1, executor.queue.size(), "then exactly one retry is scheduled");
    }

    @Test
    void concurrentGetPutAndInvalidateKeepTheCacheConsistentAndBounded() throws Exception {
        int maxEntries = 16;
        QueueExecutor executor = new QueueExecutor();
        AtomicLong now = new AtomicLong(1_000);
        RefreshingCache<Integer, Integer> cache =
                new RefreshingCache<>(key -> key * 10, executor, now::get, 100, 1_000, 10, maxEntries, e -> {});
        List<Throwable> failures = new CopyOnWriteArrayList<>();

        race(THREADS, thread -> {
            for (int round = 0; round < 500; round++) {
                int key = (thread * 31 + round) % 64;
                switch (round % 5) {
                    case 0 -> cache.put(key, key * 10);
                    case 1 -> cache.invalidate(key);
                    case 2 -> {
                        Integer v = cache.getAsync(key, null);
                        if (v != null && v != key * 10) failures.add(new AssertionError(key + " -> " + v));
                    }
                    case 3 -> {
                        Integer v = cache.getBlocking(key);
                        if (v == null || v != key * 10) failures.add(new AssertionError(key + " -> " + v));
                    }
                    default -> {
                        if (round % 50 == 4) cache.invalidateAll();
                        else cache.peek(key);
                    }
                }
                if (cache.size() > maxEntries) failures.add(new AssertionError("over bound: " + cache.size()));
            }
        });

        assertTrue(failures.isEmpty(), () -> "inconsistent reads: " + failures);
        assertTrue(cache.size() <= maxEntries);
        executor.runAll(); // the queued refreshes drain cleanly against the final state
        assertTrue(cache.size() <= maxEntries);
    }

    @Test
    void concurrentBlockingLookupsOfAColdKeyAllGetTheLoadedValue() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        RefreshingCache<String, String> cache = new RefreshingCache<>(
                key -> {
                    loads.incrementAndGet();
                    return "v";
                },
                Runnable::run,
                () -> 1_000L,
                100,
                1_000,
                10,
                8,
                e -> {});
        List<String> seen = new CopyOnWriteArrayList<>();

        race(THREADS, i -> seen.add(cache.getBlocking("k")));

        assertEquals(THREADS, seen.size());
        assertTrue(seen.stream().allMatch("v"::equals));
        assertTrue(loads.get() >= 1 && loads.get() <= THREADS, "blocking callers may each load, never more");
        int before = loads.get();
        assertEquals("v", cache.getBlocking("k"));
        assertEquals(before, loads.get(), "once loaded, a lookup is served from memory");
    }
}
