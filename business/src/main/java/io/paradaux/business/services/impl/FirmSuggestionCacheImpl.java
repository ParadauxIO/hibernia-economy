package io.paradaux.business.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.Business;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmSuggestionCache;
import io.paradaux.common.cache.RefreshingCache;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.stream.Collectors;
import org.bukkit.Bukkit;

/**
 * Default {@link FirmSuggestionCache}: an in-memory, stale-while-revalidate cache of firm
 * display names for command tab-completion (PAR-13, PAR-592). Lookups never touch the
 * database on the calling thread: a missing or stale entry schedules a single-flight
 * refresh on the async scheduler and the caller gets the last-known names (or none).
 */
@Singleton
public class FirmSuggestionCacheImpl implements FirmSuggestionCache {

    /** After this a cached pool is refreshed in the background (still served meanwhile). */
    static final long TTL_MS = 30_000L;

    /** After this a cached pool is dropped rather than served stale. */
    static final long HARD_TTL_MS = 300_000L;

    /** Bound on per-player entries (LRU); the active pool is a single entry. */
    static final int MAX_PLAYERS = 2_048;

    private static final Object ACTIVE_KEY = new Object();

    private final RefreshingCache<UUID, List<String>> byPlayer;
    private final RefreshingCache<Object, Set<String>> active;

    @Inject
    public FirmSuggestionCacheImpl(FirmService firms, Business plugin) {
        this(
                firms,
                System::currentTimeMillis,
                task -> Bukkit.getScheduler().runTaskAsynchronously(plugin, task),
                e -> plugin.getLogger().log(Level.WARNING, "Could not refresh firm suggestions", e));
    }

    /** Test/embedding constructor: refreshes run on {@code executor}. */
    public FirmSuggestionCacheImpl(FirmService firms, Executor executor) {
        this(firms, System::currentTimeMillis, executor, e -> {});
    }

    FirmSuggestionCacheImpl(FirmService firms, LongSupplier clock, Executor executor, Consumer<Throwable> onError) {
        this.byPlayer = new RefreshingCache<>(
                playerId -> names(firms.listOwnedOrMemberFirms(playerId)),
                executor,
                clock,
                TTL_MS,
                HARD_TTL_MS,
                TTL_MS,
                MAX_PLAYERS,
                onError);
        this.active = new RefreshingCache<>(
                ignored -> Set.copyOf(names(firms.listAllActiveFirms())),
                executor,
                clock,
                TTL_MS,
                HARD_TTL_MS,
                TTL_MS,
                1,
                onError);
    }

    /** Names of firms the player owns or is employed by; empty until the first load lands. */
    @Override
    public List<String> playerFirmNames(UUID playerId) {
        List<String> names = byPlayer.getAsync(playerId, List.of());
        return names == null ? List.of() : names;
    }

    /** Every active firm name; empty until the first load lands. */
    @Override
    public Set<String> activeFirmNames() {
        Set<String> names = active.getAsync(ACTIVE_KEY, Set.of());
        return names == null ? Set.of() : names;
    }

    @Override
    public void warm(UUID playerId) {
        playerFirmNames(playerId);
    }

    private static List<String> names(List<Firm> firms) {
        // Never suggest disbanded firms — they no longer resolve on command paths (PAR-87),
        // so completing one would just produce a "not found". (activeFirmNames is already
        // active-only; this guards the per-player pool, which includes past memberships.)
        return firms.stream()
                .filter(f -> !Boolean.TRUE.equals(f.getArchived()))
                .map(Firm::getDisplayName)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }
}
