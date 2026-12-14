package io.paradaux.business.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.Business;
import io.paradaux.business.internal.model.FirmPlayer;
import io.paradaux.business.services.FirmPlayerNameIndex;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.common.cache.RefreshingCache;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import org.bukkit.Bukkit;

/**
 * Default {@link FirmPlayerNameIndex}. A snapshot of the most recently seen players (a name-sorted
 * map plus a recency-ordered list) is loaded on the async scheduler and refreshed in the
 * background; names recorded on join live in a small overlay that wins over the snapshot until
 * a load that started after them lands.
 */
@Singleton
public class FirmPlayerNameIndexImpl implements FirmPlayerNameIndex {

    /** Snapshot age after which a background reload is scheduled. */
    static final long REFRESH_MS = 300_000L;

    /** Snapshot age after which it is dropped instead of served (the overlay still answers). */
    static final long HARD_TTL_MS = 3_600_000L;

    /** Most recently seen players held in the snapshot. */
    static final int MAX_PLAYERS = 100_000;

    /** Overlay size at which it is discarded wholesale; a reload re-establishes everything. */
    static final int MAX_OVERLAY = 2_000;

    private static final Object KEY = new Object();

    private final FirmPlayerService players;
    private final LongSupplier clock;
    private final RefreshingCache<Object, Snapshot> snapshot;
    private final Map<UUID, Entry> overlay = new ConcurrentHashMap<>();

    @Inject
    public FirmPlayerNameIndexImpl(FirmPlayerService players, Business plugin) {
        this(
                players,
                System::currentTimeMillis,
                task -> Bukkit.getScheduler().runTaskAsynchronously(plugin, task),
                e -> plugin.getLogger().log(Level.WARNING, "Could not refresh the player name index", e));
    }

    public FirmPlayerNameIndexImpl(
            FirmPlayerService players, LongSupplier clock, Executor executor, Consumer<Throwable> onError) {
        this.players = players;
        this.clock = clock;
        this.snapshot = new RefreshingCache<>(
                ignored -> load(), executor, clock, REFRESH_MS, HARD_TTL_MS, REFRESH_MS, 1, onError);
    }

    @Override
    public List<String> suggest(String prefix, int limit) {
        if (limit <= 0) return List.of();
        String p = prefix == null ? "" : prefix.trim().toLowerCase(Locale.ROOT);
        Snapshot snap = snapshot.getAsync(KEY, null);

        // Top `limit` by recency across the snapshot range plus the overlay; overlay wins per player.
        PriorityQueue<Entry> top = new PriorityQueue<>(Comparator.comparingLong(Entry::lastSeen));
        if (snap != null) {
            Iterable<Entry> range = p.isEmpty()
                    ? snap.byRecency()
                    : snap.byName()
                            .subMap(p, true, p + Character.MAX_VALUE, true)
                            .values();
            int seen = 0;
            for (Entry e : range) {
                if (overlay.containsKey(e.id())) continue;
                offer(top, e, limit);
                // The empty prefix is recency-ordered already: nothing past `limit` can win.
                if (p.isEmpty() && ++seen >= limit) break;
            }
        }
        for (Entry e : overlay.values()) {
            if (e.lower().startsWith(p)) offer(top, e, limit);
        }

        List<Entry> ordered = new ArrayList<>(top);
        ordered.sort(Comparator.comparingLong(Entry::lastSeen).reversed());
        return ordered.stream().map(Entry::name).distinct().toList();
    }

    @Override
    public void record(UUID playerId, String name) {
        if (playerId == null || name == null || name.isBlank()) return;
        if (overlay.size() >= MAX_OVERLAY) overlay.clear();
        long now = clock.getAsLong();
        // Long.MAX_VALUE: someone who just joined is the most recently seen.
        overlay.put(playerId, new Entry(playerId, name, name.toLowerCase(Locale.ROOT), Long.MAX_VALUE, now));
    }

    private static void offer(PriorityQueue<Entry> top, Entry e, int limit) {
        if (top.size() < limit) {
            top.add(e);
        } else if (e.lastSeen() > top.element().lastSeen()) {
            top.poll();
            top.add(e);
        }
    }

    private Snapshot load() {
        long started = clock.getAsLong();
        List<FirmPlayer> rows = players.listRecentPlayers(MAX_PLAYERS);
        TreeMap<String, Entry> byName = new TreeMap<>();
        List<Entry> byRecency = new ArrayList<>(rows.size());
        for (FirmPlayer row : rows) {
            UUID id = row.getUniqueId();
            String name = row.getCurrentName();
            if (id == null || name == null || name.isBlank()) continue;
            Entry e = new Entry(id, name, name.toLowerCase(Locale.ROOT), epoch(row.getLastSeen()), 0L);
            byRecency.add(e);
            byName.merge(e.lower(), e, (a, b) -> a.lastSeen() >= b.lastSeen() ? a : b);
        }
        byRecency.sort(Comparator.comparingLong(Entry::lastSeen).reversed());
        // Anything recorded before this load began is reflected in it.
        overlay.values().removeIf(e -> e.recordedAt() <= started);
        return new Snapshot(byName, byRecency);
    }

    private static long epoch(LocalDateTime t) {
        return t == null ? 0L : t.toEpochSecond(ZoneOffset.UTC);
    }

    private record Entry(UUID id, String name, String lower, long lastSeen, long recordedAt) {}

    private record Snapshot(TreeMap<String, Entry> byName, List<Entry> byRecency) {}
}
