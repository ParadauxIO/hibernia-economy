package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * How many new item codes one player may store per minute. Fixed one-minute windows per player, so up to
 * twice the limit can be stored across the boundary of two windows;
 * a window that has ended is dropped on the next sweep, so the map holds only players who stored a
 * code within the last minute. A limit of 0 or less is no limit and tracks nothing. Thread-safe.
 */
@Singleton
public class ItemRegistrationBudget {

    static final long WINDOW_MILLIS = 60_000L;

    private record Window(long start, int used) {}

    private final IntSupplier limit;
    private final LongSupplier clock;
    private final ConcurrentHashMap<UUID, Window> windows = new ConcurrentHashMap<>();
    private final AtomicLong lastSweep;

    @Inject
    public ItemRegistrationBudget(ChestShopConfiguration config) {
        this(config::getItemRegistrationMaxNewPerMinute, System::currentTimeMillis);
    }

    ItemRegistrationBudget(IntSupplier limit, LongSupplier clock) {
        this.limit = limit;
        this.clock = clock;
        this.lastSweep = new AtomicLong(clock.getAsLong());
    }

    /** A budget that never refuses. */
    public static ItemRegistrationBudget unlimited() {
        return new ItemRegistrationBudget(() -> 0, System::currentTimeMillis);
    }

    /** Whether {@link #tryAcquire} would succeed now. Uses nothing. */
    public boolean hasRoom(UUID player) {
        int max = limit.getAsInt();
        if (max <= 0) {
            return true;
        }
        Window window = windows.get(player);
        return window == null || clock.getAsLong() - window.start() >= WINDOW_MILLIS || window.used() < max;
    }

    /** Uses one unit of the player's budget; false (and nothing used) when it is spent. */
    public boolean tryAcquire(UUID player) {
        int max = limit.getAsInt();
        if (max <= 0) {
            return true;
        }
        long now = clock.getAsLong();
        sweep(now);
        boolean[] granted = new boolean[1];
        windows.compute(player, (id, window) -> {
            if (window == null || now - window.start() >= WINDOW_MILLIS) {
                granted[0] = true;
                return new Window(now, 1);
            }
            if (window.used() < max) {
                granted[0] = true;
                return new Window(window.start(), window.used() + 1);
            }
            return window;
        });
        return granted[0];
    }

    /** Players currently tracked. */
    int tracked() {
        return windows.size();
    }

    private void sweep(long now) {
        long last = lastSweep.getAndUpdate(previous -> now - previous >= WINDOW_MILLIS ? now : previous);
        if (now - last >= WINDOW_MILLIS) {
            windows.values().removeIf(window -> now - window.start() >= WINDOW_MILLIS);
        }
    }
}
