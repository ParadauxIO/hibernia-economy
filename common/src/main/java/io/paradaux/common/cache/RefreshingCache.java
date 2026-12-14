package io.paradaux.common.cache;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.jetbrains.annotations.Nullable;

/**
 * A bounded, thread-safe, stale-while-revalidate cache for lookups that are expensive
 * (database, IPC) and must not run on latency-sensitive threads such as the server main
 * thread.
 *
 * <p>Each entry has a <em>soft</em> TTL, after which it is still served but refreshed in the
 * background, and a <em>hard</em> TTL, after which it is no longer served at all. Refreshes
 * are single-flight per key: any number of concurrent or repeated lookups of a stale or
 * missing key schedule at most one load on the {@link Executor}. A failed refresh keeps the
 * previous value (until its hard TTL), backs off one soft TTL, and is reported to the error
 * handler.
 *
 * <p>Two access modes:
 * <ul>
 *   <li>{@link #getAsync} never invokes the loader on the calling thread: it returns the
 *       last-known value or a fallback and schedules a refresh when needed.</li>
 *   <li>{@link #getBlocking} returns a servable value without loading, but on a cold or
 *       expired key it loads on the calling thread. Only use it where the caller is allowed
 *       to block or where a wrong fallback would be worse than a slow answer.</li>
 * </ul>
 *
 * <p>A loader that returns {@code null} caches the absence of a value for the (usually
 * shorter) negative TTL.
 */
public final class RefreshingCache<K, V> {

    private final Function<K, @Nullable V> loader;
    private final Executor executor;
    private final LongSupplier clock;
    private final long softTtlMs;
    private final long hardTtlMs;
    private final long negativeTtlMs;
    private final Consumer<Throwable> onError;
    private final Map<K, Slot<V>> entries;
    private final Map<K, Boolean> inFlight = new ConcurrentHashMap<>();

    /**
     * @param loader        loads a value; runs on the executor (async) or the caller (blocking)
     * @param executor      runs background refreshes
     * @param clock         millisecond clock, injectable for tests
     * @param softTtlMs     age after which a served value is refreshed in the background
     * @param hardTtlMs     age after which a value is no longer served ({@code >= softTtlMs})
     * @param negativeTtlMs soft and hard TTL for a {@code null} result
     * @param maxEntries    LRU bound on retained entries
     * @param onError       receives loader failures
     */
    public RefreshingCache(
            Function<K, @Nullable V> loader,
            Executor executor,
            LongSupplier clock,
            long softTtlMs,
            long hardTtlMs,
            long negativeTtlMs,
            int maxEntries,
            Consumer<Throwable> onError) {
        if (maxEntries <= 0) throw new IllegalArgumentException("maxEntries must be positive");
        if (hardTtlMs < softTtlMs) throw new IllegalArgumentException("hardTtlMs must be >= softTtlMs");
        this.loader = loader;
        this.executor = executor;
        this.clock = clock;
        this.softTtlMs = softTtlMs;
        this.hardTtlMs = hardTtlMs;
        this.negativeTtlMs = negativeTtlMs;
        this.onError = onError;
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, Slot<V>> eldest) {
                return size() > maxEntries;
            }
        };
    }

    /**
     * Returns the last-known value (fresh or stale, within the hard TTL) or {@code fallback},
     * scheduling a background refresh if the key is missing or past its soft TTL. Never runs
     * the loader on the calling thread.
     */
    public @Nullable V getAsync(K key, @Nullable V fallback) {
        Slot<V> e = lookup(key);
        long now = clock.getAsLong();
        if (e == null || e.expired(now)) {
            refreshAsync(key);
            return fallback;
        }
        if (e.stale(now)) refreshAsync(key);
        return e.value();
    }

    /**
     * Returns a servable value, refreshing a stale one in the background; on a cold or expired
     * key loads on the calling thread.
     */
    public @Nullable V getBlocking(K key) {
        Slot<V> e = lookup(key);
        long now = clock.getAsLong();
        if (e != null && !e.expired(now)) {
            if (e.stale(now)) refreshAsync(key);
            return e.value();
        }
        try {
            V loaded = loader.apply(key);
            store(key, loaded);
            return loaded;
        } catch (RuntimeException ex) {
            onError.accept(ex);
            throw ex;
        }
    }

    /** The servable value for {@code key}, if any, without loading or scheduling anything. */
    public @Nullable V peek(K key) {
        Slot<V> e = lookup(key);
        return (e == null || e.expired(clock.getAsLong())) ? null : e.value();
    }

    /** Seed or overwrite an entry with a value the caller already holds (counts as freshly loaded). */
    public void put(K key, @Nullable V value) {
        store(key, value);
    }

    /** Drop one entry; the next lookup treats it as missing. */
    public void invalidate(K key) {
        synchronized (entries) {
            entries.remove(key);
        }
    }

    /** Drop every entry. */
    public void invalidateAll() {
        synchronized (entries) {
            entries.clear();
        }
    }

    /** Current number of retained entries. */
    public int size() {
        synchronized (entries) {
            return entries.size();
        }
    }

    private @Nullable Slot<V> lookup(K key) {
        synchronized (entries) {
            return entries.get(key);
        }
    }

    private void store(K key, @Nullable V value) {
        long now = clock.getAsLong();
        synchronized (entries) {
            entries.put(key, new Slot<>(value, now, now, softTtlMs, hardTtlMs, negativeTtlMs));
        }
    }

    private void refreshAsync(K key) {
        if (inFlight.putIfAbsent(key, Boolean.TRUE) != null) return;
        try {
            executor.execute(() -> {
                try {
                    store(key, loader.apply(key));
                } catch (RuntimeException ex) {
                    onError.accept(ex);
                    markAttempted(key);
                } finally {
                    inFlight.remove(key);
                }
            });
        } catch (RuntimeException rejected) {
            // Executor unavailable (e.g. plugin disabling): keep serving what we have.
            inFlight.remove(key);
            onError.accept(rejected);
        }
    }

    /** After a failed refresh, back off one soft TTL before retrying, keeping the old value. */
    private void markAttempted(K key) {
        long now = clock.getAsLong();
        synchronized (entries) {
            Slot<V> old = entries.get(key);
            if (old != null) entries.put(key, old.withAttemptedAt(now));
        }
    }

    private record Slot<V>(
            @Nullable V value, long loadedAt, long attemptedAt, long softTtlMs, long hardTtlMs, long negativeTtlMs) {

        boolean stale(long now) {
            return now - attemptedAt >= (value == null ? negativeTtlMs : softTtlMs);
        }

        boolean expired(long now) {
            return now - loadedAt >= (value == null ? negativeTtlMs : hardTtlMs);
        }

        Slot<V> withAttemptedAt(long now) {
            return new Slot<>(value, loadedAt, now, softTtlMs, hardTtlMs, negativeTtlMs);
        }
    }
}
