package io.paradaux.chestshop.services;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Allows one {@code /find} search in flight per player and a configurable pause between the starts of
 * two searches ({@code FIND_SEARCH_COOLDOWN_MILLIS}; {@code 0} turns the pause off, the one-in-flight
 * rule stays). The setting is read on each search, so a reload applies it. Thread-safe.
 */
@Singleton
public final class FindSearchLimiter {
    private static final int PRUNE_THRESHOLD = 512;

    private final LongSupplier clockMillis;
    private final LongSupplier cooldownMillis;
    private final Map<UUID, Long> lastStart = new HashMap<>();
    private final Set<UUID> running = new HashSet<>();

    @Inject
    public FindSearchLimiter(ChestShopConfiguration config) {
        this(System::currentTimeMillis, config::getFindSearchCooldownMillis);
    }

    public FindSearchLimiter(LongSupplier clockMillis, LongSupplier cooldownMillis) {
        this.clockMillis = clockMillis;
        this.cooldownMillis = cooldownMillis;
    }

    /** Whether the player may start a search; when true the caller must call {@link #finish} afterwards. */
    public synchronized boolean tryStart(UUID player) {
        long now = clockMillis.getAsLong();
        long cooldown = Math.max(0, cooldownMillis.getAsLong());
        if (running.contains(player)) return false;
        if (cooldown > 0) {
            Long last = lastStart.get(player);
            if (last != null && now - last < cooldown) return false;
            if (lastStart.size() >= PRUNE_THRESHOLD) lastStart.values().removeIf(t -> now - t >= cooldown);
            lastStart.put(player, now);
        } else {
            lastStart.clear();
        }
        running.add(player);
        return true;
    }

    public synchronized void finish(UUID player) {
        running.remove(player);
    }
}
