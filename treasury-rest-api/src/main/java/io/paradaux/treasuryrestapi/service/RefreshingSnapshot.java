package io.paradaux.treasuryrestapi.service;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One value that is slow to load, held in memory and reloaded in the background.
 *
 * <ul>
 *   <li>Loads run on the executor, never on a reader's thread, and never overlap.</li>
 *   <li>While no value is held, a reader starts a load and waits for it, for at
 *       most {@code maxWait}. Readers that arrive meanwhile wait for the same load.
 *       A reader whose wait runs out, or whose load failed, gets
 *       {@link Unavailable}.</li>
 *   <li>Once a value is held, readers never wait: a reader that finds a reload due
 *       gets the held value and starts the reload.</li>
 *   <li>A reload is due {@code refreshAfter} after a load. A failed load is tried
 *       again {@code retryAfter} after it, and until then a held value stays in
 *       use. Either pause is stretched to {@code restFactor} times the time the
 *       load took, so loading takes a bounded share of the source's time however
 *       slow the source is.</li>
 * </ul>
 */
final class RefreshingSnapshot<T> {

    private static final Logger log = LoggerFactory.getLogger(RefreshingSnapshot.class);

    /** No value is held, and none can be had right now. */
    static final class Unavailable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final String name;
    private final Supplier<T> loader;
    private final Executor executor;
    private final LongSupplier nanoClock;
    private final long refreshAfterNanos;
    private final long retryAfterNanos;
    private final long maxWaitNanos;
    private final int restFactor;

    private final Object lock = new Object();
    /** The held value; {@code null} until the first load succeeds. Guarded by {@code lock}. */
    private T value;
    /** The load that is queued or running, if any. Guarded by {@code lock}. */
    private CompletableFuture<T> inFlight;
    /** The earliest {@code nanoClock} reading at which the next load may start. Guarded by {@code lock}. */
    private long nextLoadAt;
    /** Raised by {@link #clear()}, so a load that started before it is not kept. Guarded by {@code lock}. */
    private long generation;

    RefreshingSnapshot(
            String name,
            Supplier<T> loader,
            Executor executor,
            LongSupplier nanoClock,
            Duration refreshAfter,
            Duration retryAfter,
            Duration maxWait,
            int restFactor) {
        this.name = name;
        this.loader = loader;
        this.executor = executor;
        this.nanoClock = nanoClock;
        this.refreshAfterNanos = refreshAfter.toNanos();
        this.retryAfterNanos = retryAfter.toNanos();
        this.maxWaitNanos = maxWait.toNanos();
        this.restFactor = restFactor;
        this.nextLoadAt = nanoClock.getAsLong();
    }

    /** The held value, or the first one once it has loaded. */
    T get() {
        CompletableFuture<T> load;
        synchronized (lock) {
            boolean loadDue = nanoClock.getAsLong() - nextLoadAt >= 0;
            if (value != null) {
                T held = value;
                if (loadDue) {
                    // Nobody waits for a reload: its result reaches later readers as the held value.
                    var _ = startLoad();
                }
                return held;
            }
            load = loadDue || inFlight != null ? startLoad() : null;
        }
        if (load == null) {
            throw new Unavailable(name + " is not loaded, and its last load failed", null);
        }
        try {
            return load.get(maxWaitNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            throw new Unavailable(name + " is still loading", e);
        } catch (ExecutionException e) {
            throw new Unavailable(name + " could not be loaded", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("interrupted while waiting for " + name, e);
        }
    }

    /** Drops the held value, so the next reader loads it afresh. */
    void clear() {
        synchronized (lock) {
            generation++;
            value = null;
            inFlight = null;
            nextLoadAt = nanoClock.getAsLong();
        }
    }

    /** The load in flight, started now if there is none. Call with {@code lock} held. */
    private CompletableFuture<T> startLoad() {
        if (inFlight != null) {
            return inFlight;
        }
        CompletableFuture<T> load = new CompletableFuture<>();
        long startedGeneration = generation;
        inFlight = load;
        try {
            executor.execute(() -> runLoad(load, startedGeneration));
        } catch (RejectedExecutionException e) {
            finish(load, startedGeneration, null, e, 0);
        }
        return load;
    }

    private void runLoad(CompletableFuture<T> load, long startedGeneration) {
        long started = nanoClock.getAsLong();
        T loaded = null;
        Throwable failure = null;
        try {
            loaded = Objects.requireNonNull(loader.get(), "the loader returned null");
        } catch (RuntimeException | Error e) {
            failure = e;
        }
        finish(load, startedGeneration, loaded, failure, nanoClock.getAsLong() - started);
        if (failure instanceof Error error) {
            throw error;
        }
    }

    private void finish(CompletableFuture<T> load, long startedGeneration, T loaded, Throwable failure, long took) {
        boolean held;
        synchronized (lock) {
            // A load that clear() overtook is not kept; inFlight is then a later load, or none.
            if (generation == startedGeneration) {
                inFlight = null;
                if (failure == null) {
                    value = loaded;
                }
                long pause = failure == null ? refreshAfterNanos : retryAfterNanos;
                nextLoadAt = nanoClock.getAsLong() + Math.max(pause, took * restFactor);
            }
            held = value != null;
        }
        long tookMillis = TimeUnit.NANOSECONDS.toMillis(took);
        if (failure == null) {
            log.info("{} loaded in {} ms", name, tookMillis);
            load.complete(loaded);
        } else {
            log.error(
                    "{} failed to load after {} ms; {}",
                    name,
                    tookMillis,
                    held ? "the one loaded earlier stays in use" : "none is held",
                    failure);
            load.completeExceptionally(failure);
        }
    }
}
