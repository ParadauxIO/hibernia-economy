package io.paradaux.treasury.services.cache;

import io.paradaux.treasury.api.BalanceDisplayApi;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Bounded demand-driven cache. Only the background pump may invoke the loader. */
public final class BalanceDisplayCache implements BalanceDisplayApi, Runnable, AutoCloseable {
    static final long REFRESH_MILLIS = 5_000;
    static final long IDLE_MILLIS = 60_000;
    static final int MAX_ENTRIES = 2048;
    static final int BATCH_SIZE = 256;

    private static final class Entry {
        BigDecimal value;
        long lastRequested;
        long nextRefresh;

        Entry(long now) {
            lastRequested = now;
            nextRefresh = now;
        }
    }

    private final Map<UUID, Entry> entries = new LinkedHashMap<>();
    private final Function<List<UUID>, Map<UUID, BigDecimal>> loader;
    private final LongSupplier clock;
    private final Logger logger;
    private boolean refreshing;
    private boolean closed;

    public BalanceDisplayCache(Function<List<UUID>, Map<UUID, BigDecimal>> loader, Logger logger) {
        this(loader, logger, () -> System.nanoTime() / 1_000_000);
    }

    BalanceDisplayCache(Function<List<UUID>, Map<UUID, BigDecimal>> loader, Logger logger, LongSupplier clock) {
        this.loader = loader;
        this.logger = logger;
        this.clock = clock;
    }

    @Override
    public synchronized BigDecimal getCachedBalance(UUID uuid) {
        if (closed) return null;
        long now = clock.getAsLong();
        Entry entry = entries.get(uuid);
        if (entry == null) {
            if (entries.size() >= MAX_ENTRIES) return null;
            entry = new Entry(now);
            entries.put(uuid, entry);
        }
        entry.lastRequested = now;
        return entry.value;
    }

    /** Called once per second asynchronously; overlapping ticks do not start more work. */
    @Override
    public void run() {
        List<UUID> due = new ArrayList<>();
        synchronized (this) {
            if (closed || refreshing) return;
            long now = clock.getAsLong();
            entries.entrySet().removeIf(e -> now - e.getValue().lastRequested >= IDLE_MILLIS);
            entries.forEach((uuid, entry) -> {
                if (now >= entry.nextRefresh) due.add(uuid);
            });
            if (due.isEmpty()) return;
            refreshing = true;
        }
        try {
            for (int start = 0; start < due.size(); start += BATCH_SIZE) {
                List<UUID> batch = List.copyOf(due.subList(start, Math.min(start + BATCH_SIZE, due.size())));
                synchronized (this) {
                    if (closed) return;
                }
                Map<UUID, BigDecimal> values = null;
                try {
                    values = loader.apply(batch);
                } catch (RuntimeException failure) {
                    logger.log(Level.WARNING, "Could not refresh Treasury display balances", failure);
                }
                synchronized (this) {
                    if (closed) return;
                    long next = clock.getAsLong() + REFRESH_MILLIS;
                    for (UUID uuid : batch) {
                        Entry entry = entries.get(uuid);
                        if (entry == null) continue;
                        if (values != null && values.containsKey(uuid)) entry.value = values.get(uuid);
                        entry.nextRefresh = next;
                    }
                }
            }
        } finally {
            synchronized (this) {
                refreshing = false;
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        entries.clear();
    }
}
