package io.paradaux.chestshop.services;

import io.paradaux.treasury.api.MarketApi;
import io.paradaux.treasury.api.market.ChestShopSaleRecord;
import io.paradaux.treasury.api.market.ChestShopShopRecord;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * One FIFO for registry mutations from discovery, trades, toggles and hopper observations.
 * Only immutable records/scalars cross this boundary; no Bukkit objects enter the worker.
 * Sale recording stays synchronous because Treasury dispatches a Bukkit sale event there.
 *
 * <p>Treasury lets persistence errors propagate. A queued write that fails with a deadlock (a
 * rolled-back transaction or vendor code 1213) is retried a bounded number of times with a short
 * backoff on the worker, which keeps per-position order. Any other failure, including a connection
 * wait, a statement timeout or a lock wait timeout, is final at once. A final failure is counted,
 * logged as one line with the exception class and message, and reported to the optional failure
 * callback. A failed sale record is counted and logged but never blocks the
 * trade that produced it.
 */
@Slf4j
public final class OrderedMarketWriter implements MarketApi, AutoCloseable {
    private final MarketApi delegate;
    private final MeasuredExecutor worker = new MeasuredExecutor(1, "ChestShop-registry-");
    private final java.util.concurrent.atomic.LongAccumulator peakWait =
            new java.util.concurrent.atomic.LongAccumulator(Long::max, 0);

    private static final long[] DEFAULT_RETRY_DELAYS_MS = {250, 1000};

    private final long[] retryDelaysMs;
    private final AtomicLong failedWrites = new AtomicLong();
    private final AtomicLong failedSales = new AtomicLong();
    private volatile boolean closing;
    private final java.util.Map<Position, Slot> pending = new java.util.HashMap<>();
    private final AtomicLong coalesced = new AtomicLong();

    public String summary() {
        return worker.summary() + ", peak write barrier " + peakWait.get() / 1000 + " µs, failed writes "
                + failedWrites.get() + ", failed sales " + failedSales.get() + ", coalesced " + coalesced.get();
    }

    public OrderedMarketWriter(MarketApi delegate) {
        this(delegate, DEFAULT_RETRY_DELAYS_MS);
    }

    /** As {@link #OrderedMarketWriter(MarketApi)}; one retry follows each delay, in milliseconds. */
    OrderedMarketWriter(MarketApi delegate, long[] retryDelaysMs) {
        this.delegate = delegate;
        this.retryDelaysMs = retryDelaysMs.clone();
    }

    private static final int MAX_CAUSE_DEPTH = 16;

    /**
     * Whether a second try can succeed: a deadlock (a rolled-back transaction or vendor code 1213).
     * Connection waits, statement timeouts and lock wait timeouts are final, because each of them can
     * hold the single writer thread for many seconds.
     */
    static boolean retryable(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++, cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLTransactionRollbackException) return true;
            if (cause instanceof java.sql.SQLException sql && sql.getErrorCode() == 1213) return true;
        }
        return false;
    }

    /**
     * Run a write on the worker, retrying a deadlock a bounded number of times. Returns
     * whether it succeeded.
     */
    private boolean attempt(Runnable write) {
        RuntimeException last = null;
        for (int attempt = 0; attempt <= retryDelaysMs.length; attempt++) {
            if (attempt > 0) {
                if (closing) break;
                try {
                    Thread.sleep(retryDelaysMs[attempt - 1]);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                write.run();
                return true;
            } catch (RuntimeException e) {
                last = e;
                if (!retryable(e)) break;
            }
        }
        failedWrites.incrementAndGet();
        log.warn("ChestShop registry write failed: {}", describe(last));
        return false;
    }

    /** One line for a log: the exception class and message, without a stack trace. */
    private static String describe(Throwable failure) {
        return failure == null ? "unknown" : failure.getClass().getName() + ": " + failure.getMessage();
    }

    /**
     * Queue a job that is not an upsert, stock update or deactivation. It ends slot sharing for all
     * positions in the same step as it takes its place in the queue, so a later write for any
     * position cannot share a slot that is ahead of it.
     */
    private void executeExclusive(Runnable job) {
        synchronized (pending) {
            pending.clear();
            worker.execute(job);
        }
    }

    /** As {@link #executeExclusive(Runnable)}, for a caller that waits for the job. */
    private CompletableFuture<Void> runExclusive(Runnable job) {
        synchronized (pending) {
            pending.clear();
            return CompletableFuture.runAsync(job, worker);
        }
    }

    private void enqueue(Runnable write) {
        enqueue(write, null);
    }

    private void enqueue(Runnable write, Runnable onFailure) {
        executeExclusive(() -> run(write, onFailure));
    }

    private void run(Runnable write, Runnable onFailure) {
        if (!attempt(write) && onFailure != null) {
            try {
                onFailure.run();
            } catch (RuntimeException e) {
                log.debug("ChestShop registry failure callback failed", e);
            }
        }
    }

    private enum Kind {
        UPSERT,
        STOCK,
        DEACTIVATE
    }

    private record Position(String world, int x, int y, int z) {}

    /** A queued write that a newer write of the same kind for the same position may replace. */
    private static final class Slot {
        final Kind kind;
        Runnable write;
        Runnable onFailure;

        Slot(Kind kind, Runnable write, Runnable onFailure) {
            this.kind = kind;
            this.write = write;
            this.onFailure = onFailure;
        }
    }

    /**
     * Queue a write for one position. While the newest queued write for that position has the same
     * kind and has not started, the new write replaces it in its queue slot (last write wins). Any
     * write that is not an upsert, stock update or deactivation ends this sharing for all positions.
     */
    private void enqueueCoalescing(Position at, Kind kind, Runnable write, Runnable onFailure) {
        synchronized (pending) {
            Slot tail = pending.get(at);
            if (tail != null && tail.kind == kind) {
                tail.write = write;
                tail.onFailure = onFailure;
                coalesced.incrementAndGet();
                return;
            }
            Slot slot = new Slot(kind, write, onFailure);
            pending.put(at, slot);
            try {
                // Queued under the same lock as the map update, so the slot's place in the queue
                // matches the order in which the writes were accepted.
                worker.execute(() -> {
                    Runnable body;
                    Runnable failure;
                    synchronized (pending) {
                        if (pending.get(at) == slot) pending.remove(at);
                        body = slot.write;
                        failure = slot.onFailure;
                    }
                    run(body, failure);
                });
            } catch (RejectedExecutionException e) {
                if (pending.get(at) == slot) pending.remove(at); // shutting down: nothing will run this slot
                throw e;
            }
        }
    }

    /** Off-thread read barrier: wait only for mutations submitted before this call. */
    public void awaitWrites() {
        long start = System.nanoTime();
        CompletableFuture.runAsync(() -> {}, worker).join();
        peakWait.accumulate(System.nanoTime() - start);
    }

    /** As {@link #awaitWrites()}, giving up after {@code timeoutMillis}; returns whether the writes finished. */
    public boolean awaitWrites(long timeoutMillis) {
        long start = System.nanoTime();
        try {
            CompletableFuture.runAsync(() -> {}, worker).get(timeoutMillis, TimeUnit.MILLISECONDS);
            return true;
        } catch (java.util.concurrent.TimeoutException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (java.util.concurrent.ExecutionException | RejectedExecutionException e) {
            return true; // nothing left to wait for
        } finally {
            peakWait.accumulate(System.nanoTime() - start);
        }
    }

    @Override
    public void recordSale(ChestShopSaleRecord sale) {
        try {
            delegate.recordSale(sale);
        } catch (RuntimeException e) {
            failedSales.incrementAndGet(); // Treasury has already logged the cause with the sale reference
        }
    }

    @Override
    public void upsertShop(ChestShopShopRecord shop) {
        enqueueCoalescing(
                new Position(shop.world(), shop.signX(), shop.signY(), shop.signZ()),
                Kind.UPSERT,
                () -> delegate.upsertShop(shop),
                null);
    }

    /**
     * Build a row on the writer thread and upsert it in the same FIFO slot, so the database reads
     * behind {@code resolve} stay off the main thread without reordering later writes (PAR-586).
     * Completes with whether a row was written; a {@code null} row or a failure writes nothing.
     */
    public CompletableFuture<Boolean> upsertResolved(Supplier<ChestShopShopRecord> resolve) {
        CompletableFuture<Boolean> written = new CompletableFuture<>();
        try {
            // The row's position is unknown until it is resolved, so this ends slot sharing.
            executeExclusive(() -> {
                try {
                    ChestShopShopRecord shop = resolve.get();
                    boolean stored = shop != null && attempt(() -> delegate.upsertShop(shop));
                    written.complete(stored);
                } catch (RuntimeException e) {
                    failedWrites.incrementAndGet();
                    log.warn("ChestShop registry row could not be resolved: {}", describe(e));
                    written.complete(false);
                } catch (Error e) {
                    written.complete(false); // never leave a caller waiting on a dead job
                    throw e;
                }
            });
        } catch (RejectedExecutionException e) {
            written.complete(false); // shutting down
        }
        return written;
    }

    /** Reserve the FIFO slot before another sign can be placed at the same position. */
    public void deactivateIf(String world, int x, int y, int z, java.util.function.BooleanSupplier valid) {
        // The check runs once; only the database call is retried.
        executeExclusive(() -> {
            try {
                if (!valid.getAsBoolean()) return;
            } catch (RuntimeException e) {
                failedWrites.incrementAndGet();
                log.warn("ChestShop registry removal check failed: {}", describe(e));
                return;
            }
            attempt(() -> delegate.deactivateShop(world, x, y, z));
        });
    }

    @Override
    public void deactivateShop(String world, int x, int y, int z) {
        enqueueCoalescing(
                new Position(world, x, y, z), Kind.DEACTIVATE, () -> delegate.deactivateShop(world, x, y, z), null);
    }

    @Override
    public void updateShopStock(String world, int x, int y, int z, Integer stock, Integer capacity) {
        updateShopStock(world, x, y, z, stock, capacity, null);
    }

    /** As above; {@code onFailure} runs on the worker thread when the write still fails after its retries. */
    public void updateShopStock(
            String world, int x, int y, int z, Integer stock, Integer capacity, Runnable onFailure) {
        enqueueCoalescing(
                new Position(world, x, y, z),
                Kind.STOCK,
                () -> delegate.updateShopStock(world, x, y, z, stock, capacity),
                onFailure);
    }

    @Override
    public void setShopVisibility(String world, int x, int y, int z, boolean visible) {
        enqueue(() -> delegate.setShopVisibility(world, x, y, z, visible));
    }

    @Override
    public void setShopHologram(String world, int x, int y, int z, boolean visible) {
        enqueue(() -> delegate.setShopHologram(world, x, y, z, visible));
    }

    @Override
    public void setPreviewPreference(UUID player, boolean visible) {
        enqueue(() -> delegate.setPreviewPreference(player, visible));
    }

    // Import callers already run off-thread and require persistence failures to propagate.
    @Override
    public void importShop(ChestShopShopRecord shop, boolean visible, boolean hologram, Instant observedAt) {
        runExclusive(() -> delegate.importShop(shop, visible, hologram, observedAt))
                .join();
    }

    @Override
    public void importPreviewPreference(UUID player, boolean visible) {
        runExclusive(() -> delegate.importPreviewPreference(player, visible)).join();
    }

    @Override
    public void close() {
        closing = true;
        worker.shutdown();
        try {
            if (!worker.awaitTermination(15, TimeUnit.SECONDS)) {
                log.warn("ChestShop registry writer did not drain within 15 seconds during shutdown");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while draining ChestShop registry writes");
        }
    }
}
