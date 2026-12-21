package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.ShopItem;
import io.paradaux.chestshop.model.ShopItemCache;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.PreviewService;
import io.paradaux.chestshop.services.ShopDisplayService;
import io.paradaux.chestshop.services.preview.EntityPreviewRenderer;
import io.paradaux.chestshop.services.preview.PreviewRenderer;
import io.paradaux.treasury.api.market.ShopResult;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
 * through one in-flight async task at a time: a burst of chunk loads queues up behind it
 * (and is answered as one batch) instead of opening a connection per chunk.
 */
@Singleton
public class PreviewServiceImpl implements PreviewService {

    private final io.paradaux.chestshop.services.FindPresentation presentation;

    /** One queued registry lookup: a whole chunk, or (when {@code pos} is set) one sign in it. */
    private record Lookup(String world, UUID worldUuid, int chunkX, int chunkZ, String pos) {}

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

    // lookups waiting on the in-flight query; both are touched on the main thread only
    private final Deque<Lookup> pending = new ArrayDeque<>();
    private boolean lookupInFlight;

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
        render(
                shop.world(),
                shop.signX(),
                shop.signY(),
                shop.signZ(),
                () -> itemCache.decode(shop.material(), shop.itemData()));
    }

    @Override
    public void render(String worldName, int x, int y, int z, ItemStack item) {
        render(worldName, x, y, z, () -> item);
    }

    private void render(String worldName, int x, int y, int z, java.util.function.Supplier<ItemStack> itemSupplier) {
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
        // Validate the live sign before decoding registry YAML (including stale wildcard rows).
        ItemStack item = itemSupplier.get();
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
        remove(chunkKey(worldName, x >> 4, z >> 4), posKey(x, y, z));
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
        Map<String, TrackedPreview> chunk = byChunk.remove(chunkKey(worldName, chunkX, chunkZ));
        if (chunk != null) {
            chunk.values().forEach(preview -> {
                validationQueue.remove(preview);
                renderer.hide(preview.handle());
            });
        }
    }

    @Override
    public void destroyAll() {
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
        pending.add(new Lookup(worldName, world.getUID(), chunkX, chunkZ, pos));
        if (!lookupInFlight) {
            pump();
        }
    }

    /** Answer everything queued so far in one async task, then come back for what queued up meanwhile. */
    private void pump() {
        Set<Lookup> batch = new LinkedHashSet<>(pending);
        pending.clear();
        lookupInFlight = true;
        BukkitScheduler scheduler = plugin.getServer().getScheduler();
        scheduler.runTaskAsynchronously(plugin, () -> {
            Map<Lookup, List<ShopResult>> found = new LinkedHashMap<>();
            marketService.awaitWrites();
            Map<Lookup, List<ShopResult>> chunks = new LinkedHashMap<>();
            Set<Lookup> attempted = new LinkedHashSet<>();
            for (Lookup lookup : batch) {
                Lookup chunk = new Lookup(lookup.world(), lookup.worldUuid(), lookup.chunkX(), lookup.chunkZ(), null);
                try {
                    if (attempted.add(chunk)) {
                        chunks.put(
                                chunk,
                                marketService
                                        .shopQuery()
                                        .shopsInChunk(lookup.world(), lookup.chunkX(), lookup.chunkZ()));
                    }
                    if (chunks.containsKey(chunk)) found.put(lookup, chunks.get(chunk));
                } catch (RuntimeException e) {
                    // registry unreachable — leave this chunk's holograms as they are
                }
            }
            // Decode preview items here so the main-thread render finds them cached (PAR-586).
            for (List<ShopResult> shops : chunks.values()) {
                for (ShopResult shop : shops) {
                    if (!shop.hologram()) continue;
                    try {
                        itemCache.decode(shop.material(), shop.itemData());
                    } catch (RuntimeException e) {
                        // left for the render, which destroys a preview it cannot decode
                    }
                }
            }
            scheduler.runTask(plugin, () -> {
                found.forEach(this::apply);
                lookupInFlight = false;
                if (!pending.isEmpty()) {
                    pump();
                }
            });
        });
    }

    private void apply(Lookup lookup, List<ShopResult> shops) {
        World world = plugin.getServer().getWorld(lookup.world());
        if (world == null
                || !java.util.Objects.equals(lookup.worldUuid(), world.getUID())
                || !world.isChunkLoaded(lookup.chunkX(), lookup.chunkZ())) {
            return; // unloaded again before we got back
        }
        String chunkKey = chunkKey(lookup.world(), lookup.chunkX(), lookup.chunkZ());
        if (lookup.pos() != null
                && shops.stream()
                        .noneMatch(shop -> lookup.pos().equals(posKey(shop.signX(), shop.signY(), shop.signZ()))
                                && shop.hologram()
                                && (shop.worldUuid() == null || shop.worldUuid().equals(world.getUID())))) {
            remove(chunkKey, lookup.pos());
        }
        Map<String, TrackedPreview> tracked = byChunk.getOrDefault(chunkKey, Map.of());
        for (ShopResult shop : shops) {
            String pos = posKey(shop.signX(), shop.signY(), shop.signZ());
            if (lookup.pos() != null ? lookup.pos().equals(pos) : !tracked.containsKey(pos)) {
                render(shop);
            }
        }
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

    /** Reconstruct the display item: the ItemStack if stored, else the base material. */
    static ItemStack toItemStack(ShopResult shop) {
        return ShopItem.decode(shop.material(), shop.itemData());
    }

    private static String chunkKey(String world, int chunkX, int chunkZ) {
        return world + ':' + chunkX + ':' + chunkZ;
    }

    private static String posKey(int x, int y, int z) {
        return x + ":" + y + ":" + z;
    }
}
