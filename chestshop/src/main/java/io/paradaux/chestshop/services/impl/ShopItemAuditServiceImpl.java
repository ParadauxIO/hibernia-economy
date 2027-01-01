package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.ShopItemAuditService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.WildcardItems;
import io.paradaux.chestshop.utils.Permissions;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.api.market.ShopLocation;
import io.paradaux.treasury.api.market.ShopResult;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.World;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

/**
 * See {@link ShopItemAuditService}. The registry rows are read once on a worker thread; signs are
 * read on the main thread, {@value #CHECKS_PER_TICK} per tick, and only in loaded chunks. A chunk
 * that is not loaded stays queued until it is.
 */
@Singleton
@Slf4j
public class ShopItemAuditServiceImpl implements ShopItemAuditService {

    static final int CHECKS_PER_TICK = 8;
    static final int MAX_LOGGED = 50;
    static final int CHUNK_SCAN_INTERVAL_TICKS = 20;
    static final long NOTIFY_INTERVAL_MILLIS = 60_000L;
    static final long MAX_PASS_MILLIS = 30L * 60_000L;

    private record ChunkId(String world, int x, int z) {}

    private record Ready(ChunkId chunk, World world, ShopResult row) {}

    /** A sign line read on the main thread, to be resolved off it. */
    private record Read(ShopResult row, String line) {}

    private record Difference(ShopResult row, String line, String key) {}

    private final JavaPlugin plugin;
    private final MarketService market;
    private final ItemService items;
    private final SignService signs;
    private final Message message;
    private final LongSupplier clock;
    private final AtomicBoolean running = new AtomicBoolean();

    // Main thread only.
    private final Map<ChunkId, List<ShopResult>> pending = new LinkedHashMap<>();
    private final Deque<Ready> ready = new ArrayDeque<>();
    private int ticks;
    private long startedAt;
    private int inFlight;
    private boolean stopping;
    private int notLoaded;
    private int dropped;
    private volatile int mismatches;
    private long lastNotified = Long.MIN_VALUE / 2;
    private boolean listening;

    @Inject
    public ShopItemAuditServiceImpl(
            JavaPlugin plugin, MarketService market, ItemService items, SignService signs, Message message) {
        this(plugin, market, items, signs, message, System::currentTimeMillis);
    }

    ShopItemAuditServiceImpl(
            JavaPlugin plugin,
            MarketService market,
            ItemService items,
            SignService signs,
            Message message,
            LongSupplier clock) {
        this.plugin = plugin;
        this.market = market;
        this.items = items;
        this.signs = signs;
        this.message = message;
        this.clock = clock;
    }

    @Override
    public int mismatchCount() {
        return mismatches;
    }

    @Override
    public void queue(Runnable afterSnapshot) {
        if (!market.enabled() || !market.searchEnabled() || !running.compareAndSet(false, true)) {
            afterSnapshot.run();
            return;
        }
        var scheduler = plugin.getServer().getScheduler();
        AtomicBoolean afterRan = new AtomicBoolean();
        Runnable afterOnce = () -> {
            if (afterRan.compareAndSet(false, true)) {
                afterSnapshot.run();
            }
        };
        scheduler.runTaskAsynchronously(plugin, () -> {
            Map<ChunkId, List<ShopResult>> snapshot = new LinkedHashMap<>();
            boolean read = false;
            try {
                market.awaitWrites();
                Set<ChunkId> chunks = new LinkedHashSet<>();
                for (ShopLocation l : market.shopQuery().activeShopLocations(null)) {
                    chunks.add(new ChunkId(l.world(), l.signX() >> 4, l.signZ() >> 4));
                }
                for (ChunkId chunk : chunks) {
                    snapshot.put(chunk, market.shopQuery().shopsInChunk(chunk.world(), chunk.x(), chunk.z()));
                }
                read = true;
            } catch (RuntimeException e) {
                log.warn("Could not read the shop registry for the item check; it was not run", e);
            } finally {
                // Whatever went wrong, shop discovery must still be released.
                if (read) {
                    scheduler.runTask(plugin, () -> {
                        try {
                            begin(snapshot);
                        } finally {
                            afterOnce.run();
                        }
                    });
                } else {
                    running.set(false);
                    scheduler.runTask(plugin, afterOnce);
                }
            }
        });
    }

    private void begin(Map<ChunkId, List<ShopResult>> snapshot) {
        snapshot.forEach((id, rows) -> pending.put(id, new ArrayList<>(rows)));
        startedAt = clock.getAsLong();
        log.info("Checking the items of shop signs in {} chunks after the stored items were updated", pending.size());
        new BukkitRunnable() {
            @Override
            public void run() {
                if (ticks++ % CHUNK_SCAN_INTERVAL_TICKS == 0) {
                    queueLoadedChunks();
                }
                if (!stopping && clock.getAsLong() - startedAt >= MAX_PASS_MILLIS) {
                    // Stop reading signs; batches already with a worker still report back.
                    stopping = true;
                    notLoaded = pendingRows();
                    dropped = ready.size();
                    pending.clear();
                    ready.clear();
                }
                if (!stopping) {
                    readSigns();
                }
                if (pending.isEmpty() && ready.isEmpty() && inFlight == 0) {
                    cancel();
                    finish();
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    /** Move the rows of every chunk that is loaded now to the check queue. */
    private void queueLoadedChunks() {
        Iterator<Map.Entry<ChunkId, List<ShopResult>>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            ChunkId id = entry.getKey();
            World world = plugin.getServer().getWorld(id.world());
            if (world != null && world.isChunkLoaded(id.x(), id.z())) {
                entry.getValue().forEach(row -> ready.add(new Ready(id, world, row)));
                it.remove();
            }
        }
    }

    private int pendingRows() {
        return pending.values().stream().mapToInt(List::size).sum();
    }

    /**
     * Main thread: read the item line of up to {@value #CHECKS_PER_TICK} signs whose chunk is still
     * loaded (reading a block state in an unloaded chunk would load it; those rows go back to the
     * queue), then hand the lines to a worker.
     */
    private void readSigns() {
        List<Read> reads = new ArrayList<>();
        for (int i = 0; i < CHECKS_PER_TICK && !ready.isEmpty(); i++) {
            Ready next = ready.poll();
            ShopResult row = next.row();
            if (!next.world().isChunkLoaded(next.chunk().x(), next.chunk().z())) {
                pending.computeIfAbsent(next.chunk(), k -> new ArrayList<>()).add(row);
                continue;
            }
            try {
                if (next.world()
                                .getBlockAt(row.signX(), row.signY(), row.signZ())
                                .getState(false)
                        instanceof Sign sign) {
                    String[] lines = sign.getLines();
                    String line = SignService.getItem(lines);
                    if (signs.isValid(lines) && !WildcardItems.isPattern(line)) {
                        reads.add(new Read(row, line));
                    }
                }
            } catch (RuntimeException e) {
                log.debug(
                        "Could not read the shop sign at {} {} {} {}",
                        row.world(),
                        row.signX(),
                        row.signY(),
                        row.signZ(),
                        e);
            }
        }
        if (reads.isEmpty()) {
            return;
        }
        inFlight++;
        var scheduler = plugin.getServer().getScheduler();
        scheduler.runTaskAsynchronously(plugin, () -> {
            List<Difference> differences = compare(reads);
            scheduler.runTask(plugin, () -> {
                inFlight--;
                differences.forEach(d -> record(d.row(), d.line(), d.key()));
            });
        });
    }

    /** Worker thread: parsing an item line and building its key read the item store. */
    private List<Difference> compare(List<Read> reads) {
        List<Difference> differences = new ArrayList<>();
        for (Read read : reads) {
            try {
                ItemStack item = items.parse(read.line());
                String key = item == null ? null : market.itemKeyOf(item);
                if (!sameItem(read.row().itemKey(), key, item)) {
                    differences.add(new Difference(read.row(), read.line(), key));
                }
            } catch (RuntimeException e) {
                log.debug(
                        "Could not check the item of the shop sign at {} {} {} {}",
                        read.row().world(),
                        read.row().signX(),
                        read.row().signY(),
                        read.row().signZ(),
                        e);
            }
        }
        return differences;
    }

    /**
     * Whether the key a shop is registered under still means the item its sign resolves to. An item
     * stored under several codes now has the oldest one (PAR-674), so two keys that differ only in the
     * code are the same if both codes hold that item. A key that ends at the marker never had a code.
     */
    private boolean sameItem(String registered, String now, ItemStack item) {
        if (Objects.equals(registered, now)) {
            return true;
        }
        if (registered == null || now == null) {
            return false;
        }
        int code = registered.indexOf(ItemService.UNREGISTERED_KEY_MARKER) + 1;
        if (code == 0 || !now.startsWith(registered.substring(0, code))) {
            return false;
        }
        if (code == registered.length()) {
            return true;
        }
        ItemStack before = items.parse(registered);
        return before != null && before.isSimilar(item);
    }

    private void record(ShopResult row, String line, String key) {
        int count = ++mismatches;
        if (count <= MAX_LOGGED) {
            log.warn(
                    "Shop sign at {} {} {} {} (item line '{}') is registered as '{}' but now resolves to '{}'",
                    row.world(),
                    row.signX(),
                    row.signY(),
                    row.signZ(),
                    line,
                    row.itemKey(),
                    key == null ? "no item" : key);
        } else if (count == MAX_LOGGED + 1) {
            log.warn("More shop signs resolve to a different item; the rest are counted but not listed");
        }
        if (!listening) {
            listening = true;
            plugin.getServer().getPluginManager().registerEvents(new JoinNotice(), plugin);
        }
        long now = clock.getAsLong();
        if (now - lastNotified >= NOTIFY_INTERVAL_MILLIS) {
            lastNotified = now;
            for (Player player : new ArrayList<>(plugin.getServer().getOnlinePlayers())) {
                notifyIfAdmin(player);
            }
        }
    }

    private void finish() {
        if (stopping) {
            log.warn(
                    "The shop item check stopped after {} minutes; {} shops were not checked because their chunk was not loaded and {} more were dropped from the queue",
                    MAX_PASS_MILLIS / 60_000L,
                    notLoaded,
                    dropped);
        }
        if (mismatches > 0) {
            log.warn(
                    "{} shop signs resolve to a different item than the registry holds; the shops are unchanged",
                    mismatches);
        } else {
            log.info("Every checked shop sign still resolves to its registered item");
        }
        running.set(false);
    }

    private void notifyIfAdmin(Player player) {
        if (Permissions.hasNode(player, Permissions.ADMIN)) {
            message.send(player, "chestshop.item-audit.summary", "count", mismatches);
        }
    }

    /** Tells staff who join after the check found a difference. */
    private final class JoinNotice implements Listener {
        @EventHandler
        public void onJoin(PlayerJoinEvent event) {
            notifyIfAdmin(event.getPlayer());
        }
    }
}
