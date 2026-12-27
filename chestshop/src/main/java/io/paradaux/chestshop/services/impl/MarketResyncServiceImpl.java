package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.services.MarketResyncService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.MarketSyncService;
import io.paradaux.chestshop.services.PreviewService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.api.market.ShopLocation;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

/**
 * Rebuilds the live shop registry by scanning the world: for each scanned chunk
 * it upserts every valid ChestShop sign (discovery + stock/capacity refresh) and
 * deactivates any previously-registered shop in that chunk whose sign is gone.
 * The {@code /find resync} maintenance command drives it (PAR-169/174).
 *
 * <p>Only loaded chunks are scanned. Discovery and manual resync share a per-tick allowance for
 * sign checks on the main thread. Registry lookups and registration writes run on the worker
 * (PAR-586). An unload discards unfinished work until a later scan reaches that chunk.
 */
@Singleton
@Slf4j
public class MarketResyncServiceImpl implements MarketResyncService {

    /** Upper bound on chunks scanned per tick: the tile-entity scan and sign/chest copies run on the main thread. */
    static final int MAX_CHUNKS_PER_TICK = 64;

    // PAR-622 measured ~0.055 ms/shop. Share the allowance across discovery and manual resync,
    // including orphan checks. Paper still enumerates a chunk's tile entities in one call.
    static final int MAX_CHECKS_PER_TICK = 16;

    private static final long SCAN_NANOS = 2_000_000L;
    private final java.util.function.LongSupplier clock;
    private long started;
    private int budgetTick = -1;
    private int checksLeft;
    private ChunkScan discoveryScan;
    private ChunkScan manualScan;

    private final JavaPlugin plugin;
    private final MarketService marketService;
    private final SignService signService;
    private final MarketSyncService marketSync;
    private final PreviewService previews;
    private final Message message;

    private record ChunkKey(UUID worldUuid, int x, int z) {}

    // Main-thread queue; one registry lookup/scan in flight, with a tick between chunks. It holds only
    // loaded chunks: an unloading chunk is removed (PAR-622), or the queue grows without limit because
    // chunks load faster than they can be scanned.
    private final Map<ChunkKey, Chunk> discovery = new LinkedHashMap<>();
    private boolean discoveryInFlight;
    private boolean discoveryTimerRunning;

    private record DiscoveryLookup(ChunkKey key, String worldName, Map<String, SequencedSet<Position>> known) {}

    private volatile DiscoveryLookup completedDiscovery;

    private final AtomicBoolean running = new AtomicBoolean(false);

    @Inject
    public MarketResyncServiceImpl(
            JavaPlugin plugin,
            MarketService marketService,
            SignService signService,
            MarketSyncService marketSync,
            PreviewService previews,
            Message message) {
        this(plugin, marketService, signService, marketSync, previews, message, System::nanoTime);
    }

    MarketResyncServiceImpl(
            JavaPlugin plugin,
            MarketService marketService,
            SignService signService,
            MarketSyncService marketSync,
            PreviewService previews,
            Message message,
            java.util.function.LongSupplier clock) {
        this.clock = clock;
        this.plugin = plugin;
        this.marketService = marketService;
        this.signService = signService;
        this.marketSync = marketSync;
        this.previews = previews;
        this.message = message;
    }

    @Override
    public void discoverLoadedChunks() {
        if (!marketService.enabled() || !marketService.searchEnabled()) return;
        for (World world : plugin.getServer().getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) discoverChunk(chunk);
        }
    }

    @Override
    public void discoverChunk(Chunk chunk) {
        if (!marketService.enabled() || !marketService.searchEnabled()) return;
        discovery.putIfAbsent(new ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ()), chunk);
        if (!discoveryTimerRunning) {
            discoveryTimerRunning = true;
            new BukkitRunnable() {
                @Override
                public void run() {
                    DiscoveryLookup lookup = completedDiscovery;
                    if (lookup != null) {
                        if (hasBudget()) advanceDiscovery(lookup);
                        // Leave a full tick between background jobs. Do not chain one-shot
                        // continuations that make unrelated command barriers permanently busy.
                    } else if (!discoveryInFlight && !discovery.isEmpty()) {
                        pumpDiscovery();
                    }
                    if (!discoveryInFlight && discovery.isEmpty()) {
                        discoveryTimerRunning = false;
                        cancel();
                    }
                }
            }.runTaskTimer(plugin, 1L, 1L);
        }
    }

    @Override
    public void forgetChunk(Chunk chunk) {
        ChunkKey key = new ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        discovery.remove(key);
        // Discard partially visited positions even if the same chunk reloads before the next tick.
        if (discoveryScan != null && discoveryScan.key.equals(key)) {
            completedDiscovery = null;
            discoveryScan = null;
            discoveryInFlight = false;
        }
        if (manualScan != null && manualScan.key.equals(key)) manualScan.unloaded = true;
    }

    private void advanceDiscovery(DiscoveryLookup lookup) {
        ChunkKey key = lookup.key();
        // A reload during the lookup can reuse the result, but must scan the current chunk.
        Chunk chunk = discovery.get(key);
        World current = plugin.getServer().getWorld(lookup.worldName());
        try {
            if (lookup.known() != null
                    && chunk != null
                    && current != null
                    && key.worldUuid().equals(current.getUID())
                    && chunk.isLoaded()) {
                if (discoveryScan == null) discoveryScan = new ChunkScan(chunk, lookup.known());
                if (!discoveryScan.advance(null)) return;
            }
        } catch (RuntimeException e) {
            log.warn("Could not scan loaded shop chunk {} ({}, {})", lookup.worldName(), key.x(), key.z(), e);
        }
        discovery.remove(key);
        completedDiscovery = null;
        discoveryScan = null;
        discoveryInFlight = false;
    }

    private void pumpDiscovery() {
        // Queued chunks wait while registry writes are held; the timer keeps running and resumes.
        if (discovery.isEmpty() || marketService.shopWritesHeld()) return;
        discoveryInFlight = true;
        var entry = discovery.entrySet().iterator().next();
        ChunkKey key = entry.getKey();
        Chunk chunk = entry.getValue();
        // Keep the in-flight key queued so duplicate load events cannot enqueue it again.
        String worldName = chunk.getWorld().getName();
        var scheduler = plugin.getServer().getScheduler();
        scheduler.runTaskAsynchronously(plugin, () -> {
            Map<String, SequencedSet<Position>> known = null;
            try {
                marketService.awaitWrites();
                known = groupKnownByChunk(marketService.shopQuery().locationsInChunk(worldName, key.x(), key.z()));
            } catch (RuntimeException e) {
                log.warn("Could not reconcile loaded shop chunk {} ({}, {})", worldName, key.x(), key.z(), e);
            }
            completedDiscovery = new DiscoveryLookup(key, worldName, known);
        });
    }

    @Override
    public void resync(CommandSender initiator, int chunksPerTick) {
        if (!marketService.enabled() || !marketService.searchEnabled()) {
            message.send(initiator, "find.no-search");
            return;
        }
        if (!running.compareAndSet(false, true)) {
            message.send(initiator, "chestshop.resync.busy");
            return;
        }
        int perTick = Math.min(MAX_CHUNKS_PER_TICK, Math.max(1, chunksPerTick));
        message.send(initiator, "chestshop.resync.queued");
        // The only off-main step: enumerate known shop locations, then hand back to the main thread.
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            Map<String, SequencedSet<Position>> knownByChunk;
            try {
                marketService.awaitWrites();
                knownByChunk = groupKnownByChunk(marketService.shopQuery().activeShopLocations(null));
            } catch (RuntimeException e) {
                running.set(false);
                plugin.getServer()
                        .getScheduler()
                        .runTask(plugin, () -> message.send(initiator, "chestshop.resync.failed"));
                return;
            }
            plugin.getServer().getScheduler().runTask(plugin, () -> startScan(initiator, perTick, knownByChunk));
        });
    }

    private void startScan(CommandSender initiator, int perTick, Map<String, SequencedSet<Position>> knownByChunk) {
        Deque<Chunk> queue = new ArrayDeque<>();
        for (World world : plugin.getServer().getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                queue.add(chunk);
            }
        }
        int total = queue.size();
        message.send(initiator, "chestshop.resync.started", "chunks", total);

        AtomicInteger upserted = new AtomicInteger();
        new BukkitRunnable() {
            int processed = 0;
            int deactivated = 0;
            int failed;
            int ticks;

            @Override
            public void run() {
                ticks++;
                for (int i = 0; i < perTick && !queue.isEmpty() && hasBudget(); i++) {
                    Chunk chunk = queue.element();
                    try {
                        if (chunk.isLoaded() && (manualScan == null || !manualScan.unloaded)) {
                            if (manualScan == null) manualScan = new ChunkScan(chunk, knownByChunk);
                            if (!manualScan.advance(upserted)) break;
                        }
                        if (manualScan != null) deactivated += manualScan.deactivated;
                    } catch (RuntimeException e) {
                        // One chunk that cannot be scanned must not stall the rest of the scan.
                        failed++;
                        log.warn("Could not scan chunk {} during resync; skipping it", describe(chunk), e);
                    }
                    manualScan = null;
                    queue.remove();
                    processed++;
                }
                if (queue.isEmpty()) {
                    cancel();
                    if (failed > 0) log.warn("Shop resync skipped {} chunks that could not be scanned", failed);
                    finish(initiator, upserted, deactivated);
                } else if (ticks % 200 == 0) {
                    message.send(initiator, "chestshop.resync.progress", "done", processed, "total", total);
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    private static String describe(Chunk chunk) {
        try {
            return chunk.getWorld().getName() + " (" + chunk.getX() + ", " + chunk.getZ() + ")";
        } catch (RuntimeException e) {
            return "(unknown)";
        }
    }

    /** Report once every registration this scan queued has been written (or skipped). */
    private void finish(CommandSender initiator, AtomicInteger upserted, int deactivated) {
        var scheduler = plugin.getServer().getScheduler();
        scheduler.runTaskAsynchronously(plugin, () -> {
            try {
                marketService.awaitWrites();
            } finally {
                scheduler.runTask(plugin, () -> {
                    running.set(false);
                    message.send(
                            initiator,
                            "chestshop.resync.complete",
                            "upserted",
                            upserted.get(),
                            "deactivated",
                            deactivated);
                });
            }
        });
    }

    private boolean hasBudget() {
        int tick = plugin.getServer().getCurrentTick();
        if (tick != budgetTick) {
            budgetTick = tick;
            started = clock.getAsLong();
            checksLeft = MAX_CHECKS_PER_TICK;
        }
        return checksLeft > 0 && clock.getAsLong() - started < SCAN_NANOS;
    }

    private record Position(int x, int y, int z) {}

    /** Main-thread cursor. Keep block locations, never sign contents that may change between ticks. */
    private final class ChunkScan {
        final ChunkKey key;
        final World level;
        final String world;
        final Deque<Block> signs = new ArrayDeque<>();
        final SequencedSet<Position> missing;
        boolean unloaded;
        boolean found;
        int deactivated;

        ChunkScan(Chunk chunk, Map<String, SequencedSet<Position>> known) {
            level = chunk.getWorld();
            key = new ChunkKey(level.getUID(), chunk.getX(), chunk.getZ());
            world = level.getName();
            missing = known.remove(chunkKey(world, key.x(), key.z()));
            // Paper calls the predicate before constructing a BlockState. Collect only locations
            // and decline every eager state copy, including those for chests and hoppers.
            chunk.getTileEntities(
                    block -> {
                        if (block.getType().name().endsWith("_SIGN")) signs.add(block);
                        return false;
                    },
                    false);
        }

        boolean advance(AtomicInteger upserted) {
            while (!signs.isEmpty()) {
                if (!hasBudget()) return false;
                checksLeft--;
                registerIfValid(signs.remove(), upserted);
            }
            while (missing != null && !missing.isEmpty()) {
                if (!hasBudget()) return false;
                checksLeft--;
                Position pos = missing.removeFirst();
                // A player may have replaced a missing sign while the scan was suspended.
                Block block = level.getBlockAt(pos.x(), pos.y(), pos.z());
                if (!registerIfValid(block, upserted)) {
                    marketService.market().deactivateShop(world, pos.x(), pos.y(), pos.z());
                    previews.destroy(world, pos.x(), pos.y(), pos.z());
                    deactivated++;
                }
            }
            if (found) previews.loadChunk(world, key.x(), key.z());
            return true;
        }

        private boolean registerIfValid(Block block, AtomicInteger upserted) {
            if (!(block.getState(false) instanceof Sign sign)) return false;
            String[] lines = sign.getLines();
            if (!signService.isValid(lines)) return false;
            // A physically present sign is safe even if registration cannot resolve its item.
            if (missing != null) missing.remove(new Position(sign.getX(), sign.getY(), sign.getZ()));
            found = true;
            var registered = marketSync.registerShop(sign, lines);
            if (upserted != null) {
                var _ = registered.thenAccept(written -> {
                    if (written) upserted.incrementAndGet();
                });
            }
            return true;
        }
    }

    private static Map<String, SequencedSet<Position>> groupKnownByChunk(List<ShopLocation> locations) {
        Map<String, SequencedSet<Position>> byChunk = new HashMap<>();
        for (ShopLocation l : locations) {
            String key = chunkKey(l.world(), l.signX() >> 4, l.signZ() >> 4);
            byChunk.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(new Position(l.signX(), l.signY(), l.signZ()));
        }
        return byChunk;
    }

    private static String chunkKey(String world, int chunkX, int chunkZ) {
        return world + ':' + chunkX + ':' + chunkZ;
    }
}
