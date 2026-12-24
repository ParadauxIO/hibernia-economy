package io.paradaux.chestshop.services;

import static io.paradaux.chestshop.utils.InventoryUtil.getHolder;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.Sign;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Main-thread, coalesced stock refresh. Only coordinates cross the event/task boundary:
 * inventory holders and signs are resolved afresh after the transfer has completed.
 *
 * <p>The lazy index is the pending container map, not a cached assertion that a block is
 * (or is not) a shop. This also handles signs pasted by editors without stale membership
 * caches. Ordinary sorter containers pay for discovery once per batch, not per item.
 * Protection deliberately remains a separate, immediate live-world check.
 *
 * <p>Each refresh also hands the shop's measured stock to {@link ShopStockPublisher}, so
 * {@code /find} follows hopper transfers too (PAR-544). Work dropped when a chunk unloads is kept
 * and re-queued when that chunk loads; chunk loads alone queue nothing.
 */
@Singleton
public final class HopperStockRefreshService {
    static final int MAX_PENDING = 4096;
    static final int MAX_PER_TICK = 32;
    /**
     * How long a container found without a shop sign is skipped, absent any nearby block change:
     * between the base and twice the base, by position. Spreading expiry turns rediscovery of a
     * sorter network into a steady trickle rather than a burst every minute.
     */
    static final int NOT_SHOP_TTL_TICKS = 600;

    static final int MAX_NOT_SHOP = 65_536;
    private static final long PHASE_BUDGET_NANOS = 500_000;

    // Hand-written equality: these key a lookup on every hopper transfer. Coordinates are
    // compared first, and a world's UUID is normally the same instance.
    record ChunkKey(UUID world, int x, int z) {
        @Override
        public boolean equals(Object o) {
            return o instanceof ChunkKey k && x == k.x && z == k.z && (world == k.world || world.equals(k.world));
        }

        @Override
        public int hashCode() {
            return 31 * x + z;
        }
    }

    record Position(UUID world, int x, int y, int z) {
        ChunkKey chunk() {
            return new ChunkKey(world, x >> 4, z >> 4);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Position p
                    && x == p.x
                    && y == p.y
                    && z == p.z
                    && (world == p.world || world.equals(p.world));
        }

        @Override
        public int hashCode() {
            return (x * 31 + z) * 31 + y;
        }
    }

    /**
     * How long a parsed sign item is reused. Parsing consults custom-item providers and fires
     * the legacy ItemParseEvent, and dominated each refresh. After a provider reload a counter
     * may count the previous definition for this long; it never affects trades.
     */
    static final int ITEM_TTL_TICKS = 600;

    static final int MAX_PARSED_ITEMS = 1024;

    private record ParsedItem(ItemStack item, long expires) {}

    private final LinkedHashMap<String, ParsedItem> parsedItems = new LinkedHashMap<>(128, 0.75f, true);

    private final JavaPlugin plugin;
    private final ChestShopConfiguration config;
    private final ShopBlockService blocks;
    private final SignService signs;
    private final StockCounterService counters;
    private final LongSupplier nanoTime;
    // Store first-dirty ticks, so changing the interval on reload preserves FIFO order.
    private final Map<Position, Long> pending = new LinkedHashMap<>();
    private final Map<ChunkKey, Set<Position>> pendingByChunk = new HashMap<>();
    // Recovery only ever holds a single chunk at a time.
    // Overflow is represented by loaded chunk coordinates, never by more item events.
    private final Map<ChunkKey, Long> reconciliation = new LinkedHashMap<>();
    private final ArrayDeque<Position> recovery = new ArrayDeque<>();
    // Work dropped at chunk unload, restored on that chunk's next load. Positions are capped at
    // MAX_PENDING; past that, or for overflow reconciliation, the whole chunk is recounted instead.
    private final Map<ChunkKey, Set<Position>> deferred = new HashMap<>();
    private final Set<ChunkKey> deferredChunks = new LinkedHashSet<>();
    private int deferredPositions;
    // Containers last found with no shop sign, by chunk, with the tick that finding expires. Only
    // refresh work uses it: protection always checks the live world. Block changes nearby, a
    // supported world edit and chunk unload drop a chunk's entries; the TTL covers other edits.
    // One lookup per transfer: expiry by position, plus a per-chunk index used only to forget.
    private final Map<Position, Long> notShop = new HashMap<>();
    private final Map<ChunkKey, Set<Position>> notShopByChunk = new HashMap<>();
    private final ShopStockPublisher stock;
    private BukkitTask task;
    private long tick;
    // Running totals for diagnostics and the PAR-523 benchmark: positions refreshed, shop signs
    // refreshed and transfers that skipped a known non-shop. Main thread only.
    private long refreshes;
    private long signRefreshes;
    private long notShopSkips;

    @Inject
    public HopperStockRefreshService(
            JavaPlugin plugin,
            ChestShopConfiguration config,
            ShopBlockService blocks,
            SignService signs,
            StockCounterService counters,
            ShopStockPublisher stock) {
        this(plugin, config, blocks, signs, counters, stock, System::nanoTime);
    }

    HopperStockRefreshService(
            JavaPlugin plugin,
            ChestShopConfiguration config,
            ShopBlockService blocks,
            SignService signs,
            StockCounterService counters,
            ShopStockPublisher stock,
            LongSupplier nanoTime) {
        this.plugin = plugin;
        this.stock = stock;
        this.config = config;
        this.blocks = blocks;
        this.signs = signs;
        this.counters = counters;
        this.nanoTime = nanoTime;
    }

    /** Running totals since start: positions refreshed, shop signs refreshed, known non-shops skipped. */
    public record Stats(long refreshes, long signRefreshes, long notShopSkips) {}

    public Stats stats() {
        return new Stats(refreshes, signRefreshes, notShopSkips);
    }

    public void start() {
        if (task == null) {
            task = plugin.getServer().getScheduler().runTaskTimer(plugin, this::drain, 1L, 1L);
        }
    }

    public void stop() {
        if (task != null) task.cancel();
        task = null;
        clear();
        stock.flush();
    }

    private void clear() {
        pending.clear();
        pendingByChunk.clear();
        reconciliation.clear();
        recovery.clear();
        deferred.clear();
        deferredChunks.clear();
        deferredPositions = 0;
        notShop.clear();
        notShopByChunk.clear();
        parsedItems.clear();
    }

    /** No sign search, inventory scan, database call or task allocation on the transfer path. */
    public void markDirty(Inventory inventory) {
        // Most transfers have a hopper at one end: skip it before resolving any holder.
        if (!enabled() || !blocks.couldBeShopInventory(inventory)) return;
        enqueue(getHolder(inventory, false));
    }

    private boolean enabled() {
        return countersEnabled() || stock.enabled();
    }

    private boolean countersEnabled() {
        return config.isUseStockCounter() && config.getMaxShopAmount() <= 99999;
    }

    private int refreshIntervalTicks() {
        return Math.max(1, config.getHopperStockRefreshIntervalTicks());
    }

    private void enqueue(InventoryHolder holder) {
        if (holder instanceof DoubleChest chest) {
            // Keep both coordinates: a chest may split or lose one half before the drain.
            enqueue(chest.getLeftSide(false));
            enqueue(chest.getRightSide(false));
        } else if (holder instanceof Container container) {
            enqueue(position(container));
        }
    }

    private void enqueue(Position pos) {
        if (knownNotShop(pos) || pending.containsKey(pos)) return;
        if (pending.size() < MAX_PENDING) {
            pending.put(pos, tick);
            pendingByChunk
                    .computeIfAbsent(pos.chunk(), ignored -> new LinkedHashSet<>())
                    .add(pos);
        } else {
            reconcileChunk(pos.world(), pos.x() >> 4, pos.z() >> 4);
        }
    }

    private boolean knownNotShop(Position pos) {
        Long expires = notShop.get(pos);
        if (expires == null) return false;
        if (tick < expires) {
            notShopSkips++;
            return true;
        }
        notShop.remove(pos);
        notShopByChunk.computeIfPresent(pos.chunk(), (key, chunk) -> {
            chunk.remove(pos);
            return chunk.isEmpty() ? null : chunk;
        });
        return false;
    }

    private void rememberNotShop(Position pos) {
        if (notShop.size() >= MAX_NOT_SHOP) return; // past the cap, refreshes simply rediscover
        long expires = tick + NOT_SHOP_TTL_TICKS + Math.floorMod(pos.hashCode(), NOT_SHOP_TTL_TICKS);
        if (notShop.put(pos, expires) == null) {
            notShopByChunk
                    .computeIfAbsent(pos.chunk(), ignored -> new HashSet<>())
                    .add(pos);
        }
    }

    private void forgetNotShop(ChunkKey key) {
        Set<Position> dropped = notShopByChunk.remove(key);
        if (dropped != null) dropped.forEach(notShop::remove);
    }

    /**
     * A block changed at this column: containers within two blocks may have become shops (a
     * sign placed or edited, a chest joined into a double chest), so rediscover them.
     */
    public void blockChanged(UUID world, int x, int z) {
        for (int cx = (x - 2) >> 4; cx <= (x + 2) >> 4; cx++) {
            for (int cz = (z - 2) >> 4; cz <= (z + 2) >> 4; cz++) {
                forgetNotShop(new ChunkKey(world, cx, cz));
            }
        }
    }

    public void reconcileChunk(UUID world, int x, int z) {
        if (enabled()) reconciliation.putIfAbsent(new ChunkKey(world, x, z), tick);
    }

    /** Re-queue only what this chunk's unload dropped, so exploring players add no work. */
    public void loadChunk(UUID world, int x, int z) {
        ChunkKey key = new ChunkKey(world, x, z);
        Set<Position> positions = deferred.remove(key);
        if (positions != null) deferredPositions -= positions.size();
        if (!enabled()) return;
        if (deferredChunks.remove(key)) reconcileChunk(world, x, z);
        if (positions != null) positions.forEach(this::enqueue);
    }

    public void unloadChunk(UUID world, int x, int z) {
        World loaded = plugin.getServer().getWorld(world);
        if (loaded != null) stock.unloadChunk(loaded.getName(), x, z);
        ChunkKey key = new ChunkKey(world, x, z);
        forgetNotShop(key);
        Set<Position> dropped = pendingByChunk.remove(key);
        boolean recovering = !recovery.isEmpty() && recovery.getFirst().chunk().equals(key);
        boolean reconcile = reconciliation.remove(key) != null;
        if (dropped == null && !recovering && !reconcile) return;
        if (dropped == null) dropped = new LinkedHashSet<>();
        else dropped.forEach(pending::remove);
        if (recovering) {
            dropped.addAll(recovery);
            recovery.clear();
        }
        if (reconcile || deferredPositions + dropped.size() > MAX_PENDING) {
            // Recount the whole chunk on load. Past the cap the update is lost until the next change.
            if (deferredChunks.size() < MAX_PENDING) deferredChunks.add(key);
        } else {
            Set<Position> kept = deferred.computeIfAbsent(key, ignored -> new LinkedHashSet<>());
            int before = kept.size();
            kept.addAll(dropped);
            deferredPositions += kept.size() - before;
        }
    }

    public void unloadWorld(UUID world) {
        World loaded = plugin.getServer().getWorld(world);
        if (loaded != null) stock.unloadWorld(loaded.getName());
        pendingByChunk.keySet().removeIf(key -> key.world().equals(world));
        pending.keySet().removeIf(pos -> pos.world().equals(world));
        reconciliation.keySet().removeIf(key -> key.world().equals(world));
        recovery.removeIf(pos -> pos.world().equals(world));
        deferred.entrySet().removeIf(entry -> {
            if (!entry.getKey().world().equals(world)) return false;
            deferredPositions -= entry.getValue().size();
            return true;
        });
        deferredChunks.removeIf(key -> key.world().equals(world));
        notShop.keySet().removeIf(pos -> pos.world().equals(world));
        notShopByChunk.keySet().removeIf(key -> key.world().equals(world));
    }

    void drain() {
        tick++;
        if (!enabled()) {
            clear();
            return;
        }
        if (pending.isEmpty() && reconciliation.isEmpty() && recovery.isEmpty()) return;
        Set<Position> refreshedSigns = new HashSet<>();
        long start = nanoTime.getAsLong();
        for (int i = 0; i < MAX_PER_TICK && !pending.isEmpty(); i++) {
            var iterator = pending.entrySet().iterator();
            var entry = iterator.next();
            if (entry.getValue() + refreshIntervalTicks() > tick) break;
            Position pos = entry.getKey();
            iterator.remove();
            ChunkKey key = pos.chunk();
            Set<Position> group = pendingByChunk.get(key);
            group.remove(pos);
            if (group.isEmpty()) pendingByChunk.remove(key);
            refresh(pos, refreshedSigns);
            if (nanoTime.getAsLong() - start >= PHASE_BUDGET_NANOS) break;
        }
        // Reserve a separate allowance so a busy normal queue cannot starve overflow recovery.
        start = nanoTime.getAsLong();
        if (recovery.isEmpty()) beginRecovery();
        for (int i = 0; i < MAX_PER_TICK && !recovery.isEmpty(); i++) {
            refresh(recovery.removeFirst(), refreshedSigns);
            if (nanoTime.getAsLong() - start >= PHASE_BUDGET_NANOS) break;
        }
    }

    private void beginRecovery() {
        if (reconciliation.isEmpty()) return;
        var iterator = reconciliation.entrySet().iterator();
        var entry = iterator.next();
        if (entry.getValue() + refreshIntervalTicks() > tick) return;
        ChunkKey key = entry.getKey();
        iterator.remove();
        World world = plugin.getServer().getWorld(key.world());
        if (world == null || !world.isChunkLoaded(key.x(), key.z())) return;
        // One chunk enumeration per tick at most. The API call itself cannot be preempted;
        // the time budget is soft. Retain only coordinates, then pace the inventory work.
        world.getChunkAt(key.x(), key.z())
                .getTileEntities(
                        block -> {
                            if (blocks.couldBeShopContainer(block))
                                recovery.add(new Position(key.world(), block.getX(), block.getY(), block.getZ()));
                            return false;
                        },
                        false);
    }

    private ItemStack itemFor(String code) {
        ParsedItem parsed = parsedItems.get(code);
        if (parsed == null || tick >= parsed.expires()) {
            if (parsed == null && parsedItems.size() >= MAX_PARSED_ITEMS) parsedItems.pollFirstEntry();
            // Unparseable codes are remembered too, so a broken sign is not reparsed each batch.
            parsed = new ParsedItem(counters.determineItemTradedByShop(code), tick + ITEM_TTL_TICKS);
            parsedItems.put(code, parsed);
        }
        return parsed.item();
    }

    private void refresh(Position pos, Set<Position> refreshedSigns) {
        refreshes++;
        World world = plugin.getServer().getWorld(pos.world());
        if (world == null || !world.isChunkLoaded(pos.x() >> 4, pos.z() >> 4)) return;
        var block = world.getBlockAt(pos.x(), pos.y(), pos.z());
        if (!blocks.couldBeShopContainer(block) || !(block.getState(false) instanceof Container container)) {
            rememberNotShop(pos);
            return;
        }
        Inventory inventory = container.getInventory();
        boolean counting = countersEnabled();
        // Live states: snapshots copied every sign's block entity on each refresh (PAR-523).
        var shopSigns = blocks.findConnectedShopSigns(getHolder(inventory, false), false);
        if (shopSigns.isEmpty()) {
            // Most hopper traffic is ordinary sorting: skip this container until something changes.
            rememberNotShop(pos);
            return;
        }
        for (Sign sign : shopSigns) {
            boolean admin = signs.isAdminShop(sign);
            if (config.isForceUnlimitedAdminShop() && admin) continue;
            if (!refreshedSigns.add(position(sign))) continue;
            signRefreshes++;
            String code = SignService.getItem(sign);
            if (WildcardItems.isPattern(code)) {
                // Wildcard shops count by pattern and have no registry row.
                if (counting) counters.updateCounterOnQuantityLine(sign, inventory);
                continue;
            }
            ItemStack item = itemFor(code);
            if (item == null) continue;
            // Admin shops and servers without a registry still need a local count.
            InventoryService.Stock reading = admin ? null : stock.publish(sign, inventory, item);
            if (!counting) continue;
            if (reading != null) counters.updateCounterForAmount(sign, reading.amount());
            else counters.updateCounterForItem(sign, inventory, item);
        }
    }

    private static Position position(BlockState state) {
        return new Position(state.getWorld().getUID(), state.getX(), state.getY(), state.getZ());
    }
}
