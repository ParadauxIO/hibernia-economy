package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.ShopItemCache;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.PreviewService;
import io.paradaux.chestshop.services.ShopDisplayService;
import io.paradaux.chestshop.services.preview.EntityPreviewRenderer;
import io.paradaux.chestshop.services.preview.PreviewRenderer;
import io.paradaux.treasury.api.market.ShopResult;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;

/**
 * Floating item previews above shop signs — a port of the legacy chestshop-database
 * holograms. One preview per shop, a block above the sign, indexed by chunk so the
 * {@code PreviewListener} can load/unload them with the chunk. How a preview reaches players is
 * the {@link PreviewRenderer}'s business: client-side packet entities when PacketEvents is present,
 * real {@code ItemDisplay} entities otherwise. Per-player visibility (previews toggled off) and the
 * per-player chunk tracking the packet renderer needs are forwarded to it.
 *
 * <p>Threading: the registry ({@code byChunk}, the validation queue, the lookup queue) and the
 * renderer are main-thread only. Only the registry lookups and item decoding run on the async
 * thread, and they hand their results back through the scheduler.
 *
 * <p>Registry lookups go through Treasury's shared connection pool, so they are funnelled
 * through one in-flight async task at a time. Each batch waits for its updates to drain
 * across server ticks so a burst of loads cannot queue unbounded decoded items.
 */
@Singleton
@Slf4j
public class PreviewServiceImpl implements PreviewService {

    private final io.paradaux.chestshop.services.FindPresentation presentation;

    static final int MAX_UPDATES_PER_TICK = 16;
    private static final int MAX_CHUNKS_PER_BATCH = 32;

    private record ChunkRef(String world, UUID worldUuid, int x, int z) {
        String key() {
            return chunkKey(world, x, z);
        }
    }

    /** Coalesce requests for one chunk before handing them to the registry worker. */
    private static final class Request {
        final ChunkRef chunk;
        boolean wholeChunk;
        final Set<String> refresh = new LinkedHashSet<>();
        final Map<String, ShopResult> supplied = new LinkedHashMap<>();
        // Main thread only, even after dispatch. Later edits must win over queued results.
        final Set<String> superseded = new HashSet<>();

        Request(ChunkRef chunk) {
            this.chunk = chunk;
        }
    }

    /** A null shop removes a targeted preview. A null item means decoding failed. */
    private record Update(String pos, ShopResult shop, ItemStack item, boolean replace) {}

    private record PreparedChunk(Request request, Deque<Update> updates) {}

    private final JavaPlugin plugin;
    private final MarketService marketService;
    private final ShopDisplayService displays;
    private final ShopItemCache itemCache = new ShopItemCache();

    // chunkKey -> (posKey -> display)
    private final Map<String, Map<String, TrackedPreview>> byChunk = new ConcurrentHashMap<>();

    // Main-thread-only round robin. At 20 TPS each preview is visited once per 25 seconds, and a visit
    // reads the live block only if someone can currently see the preview (an unseen one has nothing to
    // reconcile yet and is rotated past for free). Above 50,000 previews the per-tick caps extend the
    // cycle rather than stalling a tick.
    private static final int CLEANUP_CYCLE_TICKS = 500;
    private static final int MAX_CHECKS_PER_TICK = 100;
    private static final int MAX_VISITS_PER_TICK = 500;
    private final LinkedHashSet<TrackedPreview> validationQueue = new LinkedHashSet<>();
    private long validationCredit;

    private final PreviewRenderer renderer;

    record TrackedPreview(
            PreviewRenderer.Handle handle,
            World world,
            int x,
            int y,
            int z,
            List<String> lines,
            ItemStack item,
            String name) {
        // Identity semantics (PAR-614): the validation queue adds/removes these constantly, and the
        // generated record hashCode would hash the whole ItemStack each time. Only the same instance
        // needs to be interchangeable; a replacement at the same position is removed before the add.
        @Override
        public boolean equals(Object other) {
            return this == other;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }

        boolean current() {
            if (!world.isChunkLoaded(x >> 4, z >> 4)) return false;
            org.bukkit.block.Block block = world.getBlockAt(x, y, z);
            // The block type is a cheap read; only a block that is still a sign pays for the
            // tile-entity state and the line deserialisation below.
            return org.bukkit.Tag.SIGNS.isTagged(block.getType())
                    && block.getState(false) instanceof org.bukkit.block.Sign sign
                    && lines.equals(java.util.Arrays.asList(sign.getLines()));
        }
    }

    private org.bukkit.scheduler.BukkitTask cleanupTask;

    /** Sign editors can bypass Bukkit sign events, so reconcile tracked previews with live blocks. */
    void pruneInvalid() {
        long start = System.nanoTime();
        try {
            prune();
        } finally {
            lastCleanupNanos = System.nanoTime() - start;
            peakCleanupNanos = Math.max(peakCleanupNanos, lastCleanupNanos);
        }
    }

    private void prune() {
        if (validationQueue.isEmpty()) {
            validationCredit = 0;
            return;
        }
        validationCredit += validationQueue.size();
        int visits = (int) Math.min(MAX_VISITS_PER_TICK, validationCredit / CLEANUP_CYCLE_TICKS);
        validationCredit %= CLEANUP_CYCLE_TICKS;
        int checked = 0;
        for (int visited = 0;
                visited < visits && checked < MAX_CHECKS_PER_TICK && !validationQueue.isEmpty();
                visited++) {
            TrackedPreview preview = validationQueue.removeFirst();
            if (!renderer.isObserved(preview.handle())) {
                validationQueue.add(preview); // nobody sees it: nothing to reconcile yet
                continue;
            }
            checked++;
            if (preview.current()) {
                validationQueue.add(preview);
            } else {
                destroy(preview.world().getName(), preview.x(), preview.y(), preview.z());
            }
        }
    }

    private final LinkedHashMap<String, Request> pending = new LinkedHashMap<>();
    // Each batch owns its cancellation state. The worker sees only the frozen request list.
    private static final class Batch {
        final Map<String, Request> live = new LinkedHashMap<>();
    }

    private Batch active;
    private int renderTick = -1;
    private int updatesLeft;
    private int visitsLeft;
    private long started;
    private final java.util.function.LongSupplier clock;
    private volatile long lastCleanupNanos;
    private volatile long peakCleanupNanos;
    private volatile int waiting;

    @Override
    public String cleanupSummary() {
        return waiting + " chunks waiting, cleanup last/peak " + lastCleanupNanos / 1000 + "/" + peakCleanupNanos / 1000
                + " µs";
    }

    public PreviewServiceImpl(JavaPlugin plugin, MarketService marketService, ShopDisplayService displays) {
        this(plugin, marketService, displays, new io.paradaux.chestshop.services.FindPresentation());
    }

    public PreviewServiceImpl(
            JavaPlugin plugin,
            MarketService marketService,
            ShopDisplayService displays,
            io.paradaux.chestshop.services.FindPresentation presentation) {
        this(plugin, marketService, displays, presentation, new EntityPreviewRenderer(plugin));
    }

    @Inject
    public PreviewServiceImpl(
            JavaPlugin plugin,
            MarketService marketService,
            ShopDisplayService displays,
            io.paradaux.chestshop.services.FindPresentation presentation,
            PreviewRenderer renderer) {
        this(plugin, marketService, displays, presentation, renderer, System::nanoTime);
    }

    PreviewServiceImpl(
            JavaPlugin plugin,
            MarketService marketService,
            ShopDisplayService displays,
            io.paradaux.chestshop.services.FindPresentation presentation,
            PreviewRenderer renderer,
            java.util.function.LongSupplier clock) {
        this.clock = clock;
        this.renderer = renderer;
        this.presentation = presentation;
        this.displays = displays;
        this.plugin = plugin;
        this.marketService = marketService;
    }

    @Override
    public void render(ShopResult shop) {
        World world = plugin.getServer().getWorld(shop.world());
        if (!shop.hologram()
                || world == null
                || (shop.worldUuid() != null && !shop.worldUuid().equals(world.getUID()))) {
            return;
        }
        int x = shop.signX(), y = shop.signY(), z = shop.signZ();
        // Direct callers can supply a stale wildcard row. Check before scheduling a decode,
        // then validate the live sign again when the result reaches the renderer.
        if (!world.isChunkLoaded(x >> 4, z >> 4)
                || !(world.getBlockAt(x, y, z).getState(false) instanceof org.bukkit.block.Sign sign)
                || io.paradaux.chestshop.services.WildcardItems.isPattern(
                        io.paradaux.chestshop.services.SignService.getItem(sign.getLines()))) {
            destroy(shop.world(), x, y, z);
            return;
        }
        enqueue(new ChunkRef(shop.world(), world.getUID(), x >> 4, z >> 4), posKey(x, y, z), shop);
    }

    @Override
    public void render(String worldName, int x, int y, int z, ItemStack item) {
        invalidate(chunkKey(worldName, x >> 4, z >> 4), posKey(x, y, z));
        renderNow(worldName, x, y, z, item);
    }

    private void renderNow(String worldName, int x, int y, int z, ItemStack item) {
        World world = plugin.getServer().getWorld(worldName);
        if (world == null) return;
        if (!world.isChunkLoaded(x >> 4, z >> 4)
                || !(world.getBlockAt(x, y, z).getState(false) instanceof org.bukkit.block.Sign sign)) {
            destroy(worldName, x, y, z);
            return;
        }
        // Each getLines() serialises the sign's components to strings, so read them exactly once (PAR-615).
        String[] signLines = sign.getLines();
        if (io.paradaux.chestshop.services.WildcardItems.isPattern(
                io.paradaux.chestshop.services.SignService.getItem(signLines))) {
            destroy(worldName, x, y, z);
            return;
        }
        if (item == null) {
            destroy(worldName, x, y, z);
            return;
        }
        List<String> lines = List.copyOf(java.util.Arrays.asList(signLines));
        if (cleanupTask == null) {
            cleanupTask = plugin.getServer().getScheduler().runTaskTimer(plugin, this::pruneInvalid, 1L, 1L);
        }

        String name = displays.previewName(worldName, x, y, z);
        String chunkId = chunkKey(worldName, x >> 4, z >> 4);
        String position = posKey(x, y, z);
        TrackedPreview existing = byChunk.getOrDefault(chunkId, Map.of()).get(position);
        if (existing != null && (existing.world() != world || !renderer.isValid(existing.handle()))) {
            destroy(worldName, x, y, z);
            existing = null;
        }
        if (existing != null
                && existing.lines().equals(lines)
                && item.equals(existing.item())
                && existing.name().equals(name)) {
            return;
        }
        PreviewRenderer.Handle handle = renderer.show(
                existing == null ? null : existing.handle(), world, x, y, z, item, name, presentation.previewScale());
        if (existing != null) {
            validationQueue.remove(existing);
        }
        TrackedPreview preview = new TrackedPreview(handle, world, x, y, z, lines, item.clone(), name);
        byChunk.computeIfAbsent(chunkId, k -> new ConcurrentHashMap<>()).put(position, preview);
        validationQueue.add(preview);
    }

    @Override
    public void destroy(String worldName, int x, int y, int z) {
        String key = chunkKey(worldName, x >> 4, z >> 4);
        String pos = posKey(x, y, z);
        invalidate(key, pos);
        remove(key, pos);
    }

    private void invalidate(String key, String pos) {
        Request current = active == null ? null : active.live.get(key);
        if (current != null) current.superseded.add(pos);
        Request waiting = pending.get(key);
        if (waiting != null) {
            waiting.refresh.remove(pos);
            waiting.supplied.remove(pos);
            if (waiting.wholeChunk) waiting.superseded.add(pos);
            else if (waiting.refresh.isEmpty() && waiting.supplied.isEmpty()) pending.remove(key);
        }
    }

    private void remove(String chunkKey, String posKey) {
        Map<String, TrackedPreview> chunk = byChunk.get(chunkKey);
        if (chunk == null) {
            return;
        }
        TrackedPreview preview = chunk.remove(posKey);
        if (preview != null) {
            validationQueue.remove(preview);
            renderer.hide(preview.handle());
        }
        if (chunk.isEmpty()) byChunk.remove(chunkKey);
    }

    @Override
    public void destroyChunk(String worldName, int chunkX, int chunkZ) {
        String key = chunkKey(worldName, chunkX, chunkZ);
        pending.remove(key);
        if (active != null) active.live.remove(key);
        Map<String, TrackedPreview> chunk = byChunk.remove(key);
        if (chunk != null) {
            chunk.values().forEach(preview -> {
                validationQueue.remove(preview);
                renderer.hide(preview.handle());
            });
        }
    }

    @Override
    public void destroyAll() {
        pending.clear();
        active = null;
        renderer.clear();
        byChunk.clear();
        itemCache.clear();
        validationQueue.clear();
        validationCredit = 0;
        if (cleanupTask != null) {
            cleanupTask.cancel();
            cleanupTask = null;
        }
    }

    @Override
    public void loadChunk(String worldName, int chunkX, int chunkZ) {
        enqueue(worldName, chunkX, chunkZ, null);
    }

    @Override
    public void loadAll() {
        // Players already online were sent their chunks before we started listening.
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            renderer.seedPlayer(player);
        }
        for (World world : plugin.getServer().getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                loadChunk(world.getName(), chunk.getX(), chunk.getZ());
            }
        }
    }

    @Override
    public void refresh(String worldName, int x, int y, int z) {
        enqueue(worldName, x >> 4, z >> 4, posKey(x, y, z));
    }

    private void enqueue(String worldName, int chunkX, int chunkZ, String pos) {
        World world = plugin.getServer().getWorld(worldName);
        if (!marketService.searchEnabled() || world == null) {
            return;
        }
        enqueue(new ChunkRef(worldName, world.getUID(), chunkX, chunkZ), pos, null);
    }

    private void enqueue(ChunkRef chunk, String pos, ShopResult supplied) {
        String key = chunk.key();
        if (pos != null) invalidate(key, pos);
        Request request = pending.computeIfAbsent(key, k -> new Request(chunk));
        if (pos == null) {
            request.wholeChunk = true;
        } else {
            pending.putFirst(key, request);
            request.superseded.remove(pos);
            if (supplied == null) request.refresh.add(pos);
            else request.supplied.put(pos, supplied);
        }
        pump();
    }

    /** Keep one bounded batch in flight until its main-thread updates have drained. */
    private void pump() {
        waiting = pending.size();
        if (active != null || pending.isEmpty()) return;
        Batch batch = new Batch();
        while (!pending.isEmpty() && batch.live.size() < MAX_CHUNKS_PER_BATCH) {
            var entry = pending.pollFirstEntry();
            batch.live.put(entry.getKey(), entry.getValue());
        }
        active = batch;
        waiting = pending.size();
        // The main thread can remove unloaded chunks from batch while the worker is reading.
        List<Request> requests = List.copyOf(batch.live.values());
        BukkitScheduler scheduler = plugin.getServer().getScheduler();
        scheduler.runTaskAsynchronously(plugin, () -> {
            Deque<PreparedChunk> ready = new ArrayDeque<>();
            try {
                marketService.awaitWrites();
                for (Request request : requests) {
                    try {
                        Deque<Update> updates = prepare(request);
                        if (!updates.isEmpty()) ready.add(new PreparedChunk(request, updates));
                    } catch (RuntimeException e) {
                        // An unreachable registry must not remove existing previews.
                        log.debug("Could not load preview chunk {}", request.chunk, e);
                    }
                }
            } finally {
                scheduler.runTask(plugin, () -> apply(batch, ready));
            }
        });
    }

    /** Worker only. Filter targets and decode once, including oversized items that bypass the cache. */
    private Deque<Update> prepare(Request request) {
        ChunkRef chunk = request.chunk;
        Deque<Update> updates = new ArrayDeque<>();
        Set<String> missing = new LinkedHashSet<>(request.refresh);
        if (request.wholeChunk || !missing.isEmpty()) {
            for (ShopResult shop : marketService.shopQuery().shopsInChunk(chunk.world(), chunk.x(), chunk.z())) {
                if (!shop.hologram()
                        || (shop.worldUuid() != null && !shop.worldUuid().equals(chunk.worldUuid()))) continue;
                String pos = posKey(shop.signX(), shop.signY(), shop.signZ());
                boolean replace = missing.remove(pos);
                if (replace || (request.wholeChunk && !request.supplied.containsKey(pos))) {
                    updates.add(decode(pos, shop, replace));
                }
            }
        }
        for (String pos : missing) updates.add(new Update(pos, null, null, true));
        request.supplied.forEach((pos, shop) -> updates.add(decode(pos, shop, true)));
        return updates;
    }

    private Update decode(String pos, ShopResult shop, boolean replace) {
        try {
            return new Update(pos, shop, itemCache.decode(shop.material(), shop.itemData()), replace);
        } catch (RuntimeException e) {
            return new Update(pos, shop, null, replace);
        }
    }

    private boolean hasRenderBudget() {
        return visitsLeft > 0 && updatesLeft > 0 && clock.getAsLong() - started < 2_000_000L;
    }

    private void apply(Batch batch, Deque<PreparedChunk> ready) {
        if (active != batch) return; // disabled or reset since dispatch
        int tick = plugin.getServer().getCurrentTick();
        if (tick != renderTick) {
            renderTick = tick;
            started = clock.getAsLong();
            visitsLeft = 512;
            updatesLeft = MAX_UPDATES_PER_TICK;
        }
        while (!ready.isEmpty() && hasRenderBudget()) {
            PreparedChunk prepared = ready.element();
            Request request = prepared.request();
            ChunkRef chunk = request.chunk;
            String key = chunk.key();
            World world = plugin.getServer().getWorld(chunk.world());
            if (!batch.live.containsKey(key)
                    || world == null
                    || !Objects.equals(chunk.worldUuid(), world.getUID())
                    || !world.isChunkLoaded(chunk.x(), chunk.z())) {
                ready.remove();
                continue;
            }
            while (hasRenderBudget() && !prepared.updates().isEmpty()) {
                visitsLeft--;
                Update update = prepared.updates().remove();
                if (request.superseded.contains(update.pos())) continue;
                try {
                    ShopResult shop = update.shop();
                    if (shop == null) {
                        updatesLeft--;
                        remove(key, update.pos());
                    } else if (update.replace()
                            || !byChunk.getOrDefault(key, Map.of()).containsKey(update.pos())) {
                        updatesLeft--;
                        renderNow(chunk.world(), shop.signX(), shop.signY(), shop.signZ(), update.item());
                    }
                } catch (RuntimeException e) {
                    log.warn("Could not update shop preview {} in {}", update.pos(), key, e);
                }
            }
            if (prepared.updates().isEmpty()) ready.remove();
        }
        if (!ready.isEmpty()) {
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> apply(batch, ready), 1L);
            return;
        }
        active = null;
        pump();
    }

    @Override
    public void resize() {
        float scale = presentation.previewScale();
        for (Map<String, TrackedPreview> chunk : byChunk.values()) {
            chunk.values().forEach(preview -> renderer.resize(preview.handle(), scale));
        }
    }

    @Override
    public void applyPreference(Player player, boolean visible) {
        renderer.applyPreference(player, visible);
    }

    @Override
    public void playerChunkLoaded(Player player, World world, int chunkX, int chunkZ) {
        renderer.chunkSent(player, world, chunkX, chunkZ);
    }

    @Override
    public void playerChunkUnloaded(Player player, World world, int chunkX, int chunkZ) {
        renderer.chunkForgotten(player, world, chunkX, chunkZ);
    }

    @Override
    public void playerLeftWorld(Player player, World world) {
        renderer.worldLeft(player, world);
    }

    @Override
    public void playerRespawned(Player player) {
        renderer.forgetPlayer(player);
    }

    @Override
    public void playerQuit(Player player) {
        renderer.playerQuit(player);
    }

    private static String chunkKey(String world, int chunkX, int chunkZ) {
        return world + ':' + chunkX + ':' + chunkZ;
    }

    private static String posKey(int x, int y, int z) {
        return x + ":" + y + ":" + z;
    }
}
