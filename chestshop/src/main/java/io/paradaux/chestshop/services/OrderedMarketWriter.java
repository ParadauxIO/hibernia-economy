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

    public String summary() {
        return worker.summary() + ", peak write barrier " + peakWait.get() / 1000 + " µs, failed writes "
                + failedWrites.get() + ", failed sales " + failedSales.get();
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

    private void enqueue(Runnable write) {
        enqueue(write, null);
    }

    private void enqueue(Runnable write, Runnable onFailure) {
        worker.execute(() -> {
            if (!attempt(write) && onFailure != null) {
                try {
                    onFailure.run();
                } catch (RuntimeException e) {
                    log.debug("ChestShop registry failure callback failed", e);
                }
            }
        });
    }

    /** Off-thread read barrier: wait only for mutations submitted before this call. */
    public void awaitWrites() {
        long start = System.nanoTime();
        CompletableFuture.runAsync(() -> {}, worker).join();
        peakWait.accumulate(System.nanoTime() - start);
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
        enqueue(() -> delegate.upsertShop(shop));
    }

    /**
     * Build a row on the writer thread and upsert it in the same FIFO slot, so the database reads
     * behind {@code resolve} stay off the main thread without reordering later writes (PAR-586).
     * Completes with whether a row was written; a {@code null} row or a failure writes nothing.
     */
    public CompletableFuture<Boolean> upsertResolved(Supplier<ChestShopShopRecord> resolve) {
        CompletableFuture<Boolean> written = new CompletableFuture<>();
        try {
            worker.execute(() -> {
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
        worker.execute(() -> {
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
        enqueue(() -> delegate.deactivateShop(world, x, y, z));
    }

    @Override
    public void updateShopStock(String world, int x, int y, int z, Integer stock, Integer capacity) {
        updateShopStock(world, x, y, z, stock, capacity, null);
    }

    /** As above; {@code onFailure} runs on the worker thread when the write still fails after its retries. */
    public void updateShopStock(
            String world, int x, int y, int z, Integer stock, Integer capacity, Runnable onFailure) {
        enqueue(() -> delegate.updateShopStock(world, x, y, z, stock, capacity), onFailure);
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
        CompletableFuture.runAsync(() -> delegate.importShop(shop, visible, hologram, observedAt), worker)
                .join();
    }

    @Override
    public void importPreviewPreference(UUID player, boolean visible) {
        CompletableFuture.runAsync(() -> delegate.importPreviewPreference(player, visible), worker)
                .join();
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
